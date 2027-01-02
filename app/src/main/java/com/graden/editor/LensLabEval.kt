package com.graden.editor

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.sin
import kotlin.math.sqrt

/** What the optics pass draws for one frame (picture height = 1). Built by [LensLabEval]; read by LensOpticsGl. */
class LensOptics {
    // Where the picture is in focus. mode: 0 none, 1 by depth (a round area when there is no depth map), 2 a band, 3 a round area, 4 split in two.
    @JvmField var mode = 0
    @JvmField var fd = 0.5f; @JvmField var fb = 0.1f; @JvmField var ff = 0.3f          // side A: focus depth, thickness, fall-off
    @JvmField var fd2 = 0.5f; @JvmField var fb2 = 0.1f; @JvmField var ff2 = 0.3f       // side B
    @JvmField var kNear = 1f; @JvmField var kFar = 1f; @JvmField var kNear2 = 1f; @JvmField var kFar2 = 1f
    @JvmField var plx = 0.5f; @JvmField var ply = 0.5f; @JvmField var pnx = 0f; @JvmField var pny = 1f   // a band's / split's origin (picture coordinates) and unit normal
    @JvmField var pBand = 0.1f; @JvmField var pFall = 0.2f; @JvmField var pFeather = 0.1f; @JvmField var seam = 0f
    @JvmField var rcx = 0.5f; @JvmField var rcy = 0.5f; @JvmField var rrx = 0.25f; @JvmField var rry = 0.25f; @JvmField var rFall = 0.5f; @JvmField var rScale = 1f
    @JvmField var gate = false; @JvmField var gateD = 0.5f; @JvmField var gateBand = 0.1f; @JvmField var gateFall = 0.2f
    // The blur: biggest radius, how fast it grows, oval stretch, bright rims, highlight boost, hexagon shape, edge softness.
    @JvmField var blurMax = 0f; @JvmField var curve = 1f; @JvmField var stretch = 1f; @JvmField var rim = 0f
    @JvmField var boost = 0f; @JvmField var hex = false; @JvmField var bubble = 0f; @JvmField var edgeBlur = 0f; @JvmField var decenter = 0f
    // Petzval swirl about a centre.
    @JvmField var swirl = 0f; @JvmField var swcx = 0.5f; @JvmField var swcy = 0.5f; @JvmField var swTan = 1f; @JvmField var swRadial = 0f
    // Light: glow, halation and veil, streaks, diffusion.
    @JvmField var glow = 0f; @JvmField var glowR = 0.02f; @JvmField var glowThr = 0.7f; @JvmField var glowKnee = 0.25f
    @JvmField var glowR3 = 1f; @JvmField var glowG3 = 1f; @JvmField var glowB3 = 1f
    @JvmField var halo = 0f; @JvmField var haloR = 0.02f; @JvmField var haloThr = 0.65f; @JvmField var veil = 0f
    @JvmField var haloR3 = 1f; @JvmField var haloG3 = 0.55f; @JvmField var haloB3 = 0.3f
    @JvmField var streak = 0f; @JvmField var streakLen = 0.2f; @JvmField var streakThr = 0.72f; @JvmField var streakFall = 2.2f
    @JvmField var streakR3 = 0.45f; @JvmField var streakG3 = 0.7f; @JvmField var streakB3 = 1f
    @JvmField var softAmt = 0f; @JvmField var softR = 0.01f; @JvmField var softDetail = 0.5f; @JvmField var softHi = 0f
    // Tone: contrast and micro-contrast loss, highlight roll-off, fine-detail sharpening, miniature saturation and contrast.
    @JvmField var contrast = 0f; @JvmField var micro = 0f; @JvmField var roll = 0f; @JvmField var sharp = 0f
    @JvmField var miniSat = 1f; @JvmField var miniCon = 1f

    /** True when the focus follows depth, so the pass wants the clip's depth map. */
    val wantsDepth: Boolean get() = mode == 1 || mode == 4 || gate

    val useful: Boolean get() = blurMax > 0f || edgeBlur > 0f || glow > 0f || halo > 0f || veil > 0f || streak > 0f || softAmt > 0f ||
        contrast > 0f || micro > 0f || roll > 0f || sharp > 0f || miniSat != 1f || miniCon != 1f

    fun depthFocus(depth: Float, band: Float, fall: Float) { mode = 1; fd = depth.coerceIn(0f, 1f); fb = band; ff = fall }
    fun roundFocus(cx: Float, cy: Float, rx: Float, ry: Float, fall: Float, mode: Int = 0) { rcx = cx; rcy = cy; rrx = rx; rry = ry; rFall = fall; if (mode != 0) this.mode = mode }
}

/**
 * Turns the ten Lens Lab lenses into numbers for one moment: the geometry (squeeze, magnification, distortion, perspective,
 * dolly) goes into [LensState], which the geometry pass already draws; the optical character (focus blur, bokeh, glow,
 * streaks, diffusion) goes into a [LensOptics] for the optics pass. Where a lens can use a depth map it does, and
 * otherwise uses a 2D stand-in.
 */
object LensLabEval {
    private fun lerp(a: Float, b: Float, t: Float) = a + (b - a) * t
    private fun rad(deg: Float) = Math.toRadians(deg.toDouble()).toFloat()

    fun apply(lens: Lens, us: Long, env: LensEnv, s: LensState) {
        val o = LensOptics()
        var any = false
        for (e in lens.fx) {
            if (!e.on) continue
            when (e.kind) {
                "anamorphic" -> anamorphic(e, us, env, s, o)
                "vintage" -> vintage(e, us, env, s, o)
                "ultrawide" -> ultrawide(e, us, env, s, o)
                "telephoto" -> telephoto(e, us, env, s, o)
                "macro" -> macro(e, us, env, s, o)
                "tiltshift" -> tiltshift(e, us, env, s, o)
                "petzval" -> petzval(e, us, env, s, o)
                "splitdiopter" -> splitDiopter(e, us, env, s, o)
                "softfocus" -> softFocus(e, us, env, s, o)
                "probe" -> probe(e, us, env, s, o)
                else -> continue
            }
            any = true
        }
        if (any && o.useful) s.optics = o
    }

    /** Where a point of the finished picture comes from in the original frame, to read the depth map there (the zoom and squeeze only). */
    private fun toSource(s: LensState, env: LensEnv, x: Float, y: Float): FloatArray {
        val qx = ((x - 0.5f) * env.aspect - s.tx) / (s.zoom * s.sx)
        val qy = (y - 0.5f - s.ty) / s.zoom
        return floatArrayOf((qx / env.aspect + 0.5f).coerceIn(0f, 1f), (qy + 0.5f).coerceIn(0f, 1f))
    }

    /** Where a lens focuses this frame: a point in the picture, and the depth there (null: no depth map). */
    private class Focus(val x: Float, val y: Float, val d: Float?, val off: Boolean)

    /** "Focus on": the chosen point, the nearest or farthest things in the scan, the AI's tracked subject, or nothing. */
    private fun focusOf(e: LensEffect, us: Long, s: LensState, env: LensEnv, x: Float = e.v("fx", us), y: Float = e.v("fy", us)): Focus {
        return when (e.v("focusMode", us).toInt()) {
            LensScan.FOCUS_OFF -> Focus(x, y, null, true)
            LensScan.FOCUS_NEAR -> Focus(x, y, env.depth?.level(0.93f) ?: depthAt(s, env, x, y), false)
            LensScan.FOCUS_FAR -> Focus(x, y, env.depth?.level(0.08f) ?: depthAt(s, env, x, y), false)
            LensScan.FOCUS_RACK -> {
                val depth = env.depth
                if (depth == null) Focus(x, y, null, false) else {
                    val far = depth.level(0.08f); val near = depth.level(0.93f)
                    Focus(x, y, far + (near - far) * e.v("pull", us), false)
                }
            }
            LensScan.FOCUS_SUBJECT -> {
                val sx = env.subjectX; val sy = env.subjectY
                if (sx == null || sy == null) Focus(x, y, depthAt(s, env, x, y), false) else Focus(sx, sy, env.subjectD, false)
            }
            else -> Focus(x, y, depthAt(s, env, x, y), false)
        }
    }

    private fun depthAt(s: LensState, env: LensEnv, x: Float, y: Float): Float? {
        val d = env.depth ?: return null
        val p = toSource(s, env, x, y)
        return d.around(p[0], p[1], 0.08f)
    }

    /** Magnifies about a picture point (it stays where it is). */
    private fun magnify(s: LensState, env: LensEnv, x: Float, y: Float, z: Float) {
        if (z == 1f) return
        val px = (x - 0.5f) * env.aspect; val py = y - 0.5f
        s.tx = s.tx * z + px * (1f - z); s.ty = s.ty * z + py * (1f - z)
        s.zoom *= z
    }

    /** A dolly-style perspective change about the subject: u > 0 pulls the background closer, u < 0 pushes it away. */
    private fun perspective(s: LensState, env: LensEnv, u: Float, k: Float, x: Float, y: Float, bgDist: Float, r: Float) {
        if (s.dolly != 0 || abs(u) < 0.01f) return
        val p = toSource(s, env, x, y)
        s.dolly = if (env.depth != null) 2 else 1
        s.du = u.coerceIn(-0.8f, 1f); s.dc = 1f; s.dK = k; s.dPx = p[0]; s.dPy = p[1]; s.dR = r
        s.dBgRel = sqrt(k); s.dDist = bgDist
        s.dSub = env.depth?.around(p[0], p[1], 0.08f) ?: 0.5f
    }

    // ---- Anamorphic ------------------------------------------------------------------------------------------------

    private fun anamorphic(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val sq = floatArrayOf(1.33f, 1.5f, 1.8f, 2.0f)[e.v("profile", us).toInt().coerceIn(0, 3)]
        val sx = if (e.v("mode", us) < 0.5f) 1f + (sq - 1f) * i else 1f / (1f + (sq - 1f) * i)
        s.sx *= sx
        if (sx < 1f) { s.zoom *= 1f / sx; s.mirror = true }
        s.k1 += e.v("edge", us) * 0.12f * i
        val ca = e.v("ca", us) * 0.014f * i
        if (ca > 0f) { s.ca = max(s.ca, ca); s.caLinear = true; s.caAx = 1f / env.aspect; s.caAy = 0f }
        s.zoom *= exp((0.5f - e.v("focus", us)) * 2f * 0.06f * e.v("breathing", us) * i)
        val ratio = floatArrayOf(0f, 2.39f, 2.55f, 2.0f, 1.85f)[e.v("crop", us).toInt().coerceIn(0, 4)]
        if (ratio > env.aspect) s.bars = 1f + (env.aspect / ratio - 1f) * e.v("bars", us) * i
        val f = focusOf(e, us, s, env)
        val bokeh = e.v("bokeh", us) * i
        if (bokeh > 0f && !f.off) {
            o.roundFocus(f.x, f.y, 0.2f, 0.2f, 0.8f)
            if (f.d != null) o.depthFocus(f.d, 0.1f, 0.3f) else o.mode = 3
            o.blurMax = max(o.blurMax, bokeh * 0.032f); o.stretch = 1f + (sq - 1f) * 1.3f * i; o.boost = max(o.boost, 0.4f)
        }
        val streak = e.v("streak", us) * i
        if (streak > 0f) {
            o.streak = max(o.streak, streak); o.streakLen = 0.08f + 0.4f * e.v("streakLen", us); o.streakThr = 0.7f; o.streakFall = 2.2f
            if (e.v("tint", us) < 0.5f) { o.streakR3 = 0.45f; o.streakG3 = 0.7f; o.streakB3 = 1f } else { o.streakR3 = 1f; o.streakG3 = 1f; o.streakB3 = 1f }
        }
        val bloom = e.v("bloom", us) * i
        if (bloom > 0f) { o.glow = max(o.glow, bloom); o.glowR = 0.012f + 0.03f * bloom; o.glowThr = 0.72f; o.glowKnee = 0.25f }
        val soft = e.v("soft", us) * i
        if (soft > 0f) { o.softAmt = max(o.softAmt, soft * 0.5f); o.softR = 0.006f + 0.01f * soft; o.softDetail = 0.6f; o.edgeBlur = max(o.edgeBlur, soft * 0.4f); o.blurMax = max(o.blurMax, 0.012f) }
    }

    // ---- Vintage cinema --------------------------------------------------------------------------------------------

    // Per profile: halation tint r, g, b, then multipliers for halation, veil, softness, bubble-rim bokeh.
    private val VINTAGE = arrayOf(
        floatArrayOf(1.0f, 0.55f, 0.30f, 1.0f, 0.8f, 1.0f, 0.0f),
        floatArrayOf(0.85f, 0.92f, 1.0f, 0.7f, 1.2f, 1.2f, 0.2f),
        floatArrayOf(1.0f, 0.75f, 0.55f, 0.6f, 0.6f, 0.8f, 1.0f),
        floatArrayOf(1.0f, 0.5f, 0.4f, 1.3f, 1.4f, 1.1f, 0.3f),
    )

    private fun vintage(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val pr = e.v("profile", us).toInt().coerceIn(0, 3); val t = VINTAGE[pr]
        val soft = e.v("soft", us) * t[5] * i
        o.softAmt = max(o.softAmt, soft * 0.8f); o.softR = max(o.softR, 0.006f + 0.016f * soft); o.softDetail = 0.35f; o.softHi = 0.1f
        val halo = e.v("halation", us) * t[3] * i
        if (halo > 0f) { o.halo = max(o.halo, halo); o.haloR = 0.018f + 0.02f * halo; o.haloThr = 0.62f; o.haloR3 = t[0]; o.haloG3 = t[1]; o.haloB3 = t[2] }
        o.veil = max(o.veil, e.v("veil", us) * t[4] * i)
        s.k1 += e.v("distortion", us) * 0.14f * i * (if (pr == 1) -0.6f else 1f)
        val ca = e.v("ca", us) * 0.012f * i
        if (ca > 0f) s.ca = max(s.ca, ca)
        o.edgeBlur = max(o.edgeBlur, e.v("edge", us) * i * 0.85f)
        o.decenter = max(o.decenter, e.v("imperf", us) * i * 0.8f)
        o.micro = max(o.micro, e.v("micro", us) * i * 0.7f)
        o.contrast = max(o.contrast, (0.1f + 0.25f * t[4] * e.v("veil", us)) * i)
        o.roll = max(o.roll, e.v("rolloff", us) * i)
        val bokeh = e.v("bokeh", us) * i
        val f = focusOf(e, us, s, env)
        if (bokeh > 0f && !f.off) {
            o.roundFocus(f.x, f.y, 0.22f, 0.22f, 0.8f)
            if (f.d != null) o.depthFocus(f.d, 0.1f, 0.3f) else o.mode = 3
            o.blurMax = max(o.blurMax, bokeh * 0.028f); o.bubble = max(o.bubble, bokeh * t[6]); o.boost = max(o.boost, 0.3f)
        }
        if (o.edgeBlur > 0f) o.blurMax = max(o.blurMax, 0.012f)
    }

    // ---- Ultra-wide ------------------------------------------------------------------------------------------------

    private fun ultrawide(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val stretch = e.v("stretch", us)
        // A rectilinear re-projection: the centre is pushed away and the edges are stretched; the nearest edge stays where it is, so nothing empty shows.
        if (i > 0f) { s.fish = true; s.fishMode = 4; s.fishTh = lerp(0.1f, 1.25f, e.v("fov", us) * i) * (0.55f + 0.45f * stretch) }
        s.k1 += e.v("barrel", us) * 0.6f * i
        val ex = e.v("expand", us) * i * 0.3f
        if (ex > 0f) { s.zoom *= 1f - ex; s.mirror = true; o.edgeBlur = max(o.edgeBlur, ex * 2f) }
        val vig = e.v("vig", us) * i * 0.6f
        if (vig > 0f) { s.vigA = max(s.vigA, vig); s.vigSize = 0.45f; s.vigFeather = 0.7f; s.vigRound = 0.5f }
        val edge = e.v("edge", us) * i
        if (edge > 0f) { o.edgeBlur = max(o.edgeBlur, edge * 0.9f); o.blurMax = max(o.blurMax, 0.012f) }
    }

    // ---- Telephoto -------------------------------------------------------------------------------------------------

    private fun telephoto(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val fl = lerp(1f, e.v("focal", us), i)
        // The camera looks at the chosen point (or follows the AI's subject), never past the edge of the frame.
        val follow = e.v("follow", us) >= 0.5f
        val lookX = if (follow) env.subjectX ?: e.v("posX", us) else e.v("posX", us)
        val lookY = if (follow) env.subjectY ?: e.v("posY", us) else e.v("posY", us)
        if (fl > 1f) {
            val room = 0.5f * (1f - 1f / fl)
            val z = s.zoom * fl
            s.tx = s.tx * fl - z * (lookX - 0.5f).coerceIn(-room, room) * env.aspect
            s.ty = s.ty * fl - z * (lookY - 0.5f).coerceIn(-room, room)
            s.zoom = z
        }
        val f = focusOf(e, us, s, env)
        val fx = if (follow) f.x else e.v("fx", us); val fy = if (follow) f.y else e.v("fy", us)
        // Compression: as if the camera stood farther back and zoomed in, the subject keeping its size.
        perspective(s, env, e.v("compress", us) * i * 0.9f * (1f - 1f / fl), 1f + 6.3f / fl, fx, fy, 0f, 0.22f)
        s.zoom *= exp((0.5f - e.v("focus", us)) * 2f * 0.05f * e.v("breathing", us) * i)
        val dof = e.v("dof", us) * i
        if (dof > 0f && !f.off) {
            o.roundFocus(f.x, f.y, 0.2f, 0.2f, 0.7f)
            if (f.d != null) o.depthFocus(f.d, 0.05f + 0.08f * (1f - dof), 0.22f) else o.mode = 3
            o.blurMax = max(o.blurMax, dof * 0.03f * (fl.coerceAtMost(4f) / 2.5f)); o.boost = max(o.boost, 0.3f)
        }
        o.edgeBlur = max(o.edgeBlur, e.v("edge", us) * i)
        if (o.edgeBlur > 0f) o.blurMax = max(o.blurMax, 0.012f)
    }

    // ---- Macro -----------------------------------------------------------------------------------------------------

    private fun macro(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val f = focusOf(e, us, s, env)
        val fx = f.x; val fy = f.y
        magnify(s, env, fx, fy, lerp(1f, e.v("mag", us), i))
        val band = e.v("band", us); val fall = lerp(0.04f, 0.35f, e.v("fall", us))
        o.roundFocus(fx, fy, 0.08f + band * 0.6f, 0.08f + band * 0.6f, fall * 1.5f)
        if (f.d != null) o.depthFocus(f.d + e.v("offset", us), band, fall) else o.mode = 3
        if (!f.off) o.blurMax = max(o.blurMax, e.v("blur", us) * i * 0.05f); o.curve = 0.8f; o.boost = max(o.boost, 0.4f)
        o.sharp = max(o.sharp, e.v("sharp", us) * i)
        o.edgeBlur = max(o.edgeBlur, e.v("edge", us) * i)
    }

    // ---- Tilt-shift ------------------------------------------------------------------------------------------------

    private fun tiltshift(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val band = e.v("band", us); val fall = e.v("fall", us)
        if (e.v("shape", us) < 0.5f) {
            val a = rad(e.v("angle", us)); val nx = sin(a); val ny = cos(a)
            val reach = abs(nx) * env.aspect + abs(ny)
            val pos = e.v("pos", us) - 0.5f
            o.mode = 2; o.pnx = nx; o.pny = ny
            o.plx = 0.5f + nx * pos * reach / env.aspect; o.ply = 0.5f + ny * pos * reach
            o.pBand = band * 0.4f; o.pFall = 0.04f + fall * 0.5f; o.rScale = 1f
        } else {
            o.mode = 3; o.rcx = e.v("cx", us); o.rcy = e.v("cy", us); o.rrx = 0.05f + band * 0.5f; o.rry = 0.05f + band * 0.5f
            o.rFall = 0.2f + fall; o.rScale = 1f
        }
        o.blurMax = max(o.blurMax, e.v("blur", us) * i * 0.07f); o.curve = 0.9f; o.boost = max(o.boost, 0.25f)
        val tilt = e.v("tilt", us) * 0.3f * i
        if (tilt != 0f) { s.persY += tilt; val k = abs(tilt); s.zoom *= 1f + 0.5f * k / (1f - 0.5f * k).coerceAtLeast(0.25f) }
        val mini = e.v("mini", us) * i
        o.miniSat = 1f + mini * 0.7f; o.miniCon = 1f + mini * 0.3f
    }

    // ---- Petzval ---------------------------------------------------------------------------------------------------

    private fun petzval(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val f = focusOf(e, us, s, env, e.v("cx", us), e.v("cy", us))
        val cx = f.x; val cy = f.y; val sep = e.v("sep", us)
        o.swirl = e.v("swirl", us) * i; o.swcx = cx; o.swcy = cy; o.swTan = 1f + o.swirl * 3.5f; o.swRadial = e.v("radial", us)
        val r = e.v("radius", us)
        o.mode = 3; o.rcx = cx; o.rcy = cy; o.rrx = r; o.rry = r; o.rFall = lerp(1.2f, 0.25f, sep); o.rScale = 1f
        val d = f.d
        if (d != null) { o.gate = true; o.gateD = d; o.gateBand = lerp(0.25f, 0.05f, sep); o.gateFall = 0.2f }
        if (!f.off) o.blurMax = max(o.blurMax, e.v("blur", us) * i * 0.045f)
        o.boost = max(o.boost, 0.35f); o.rim = 0.3f
        s.k1 += e.v("edge", us) * 0.2f * i
        o.edgeBlur = max(o.edgeBlur, e.v("edge", us) * 0.4f * i)
        val soft = e.v("soft", us) * i
        if (soft > 0f) { o.softAmt = max(o.softAmt, soft * 0.4f); o.softR = 0.008f; o.softDetail = 0.5f }
    }

    // ---- Split-diopter ---------------------------------------------------------------------------------------------

    private fun splitDiopter(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val a = rad(e.v("angle", us)); val nx = cos(a); val ny = sin(a)
        val reach = abs(nx) * env.aspect + abs(ny)
        val pos = e.v("pos", us) - 0.5f
        o.mode = 4; o.pnx = nx; o.pny = ny
        o.plx = 0.5f + nx * pos * reach / env.aspect; o.ply = 0.5f + ny * pos * reach
        o.pFeather = 0.01f + e.v("feather", us) * 0.25f
        val band = e.v("band", us)
        o.fd = e.v("nearFocus", us); o.fb = band; o.ff = 0.2f
        o.fd2 = e.v("farFocus", us); o.fb2 = band; o.ff2 = 0.2f
        val ka = e.v("blurA", us) * i; val kb = e.v("blurB", us) * i
        o.kNear = ka; o.kFar = ka; o.kNear2 = kb; o.kFar2 = kb
        o.seam = e.v("seam", us) * i
        if (ka > 0f || kb > 0f || o.seam > 0f) o.blurMax = max(o.blurMax, 0.055f)
        o.curve = 1f; o.boost = max(o.boost, 0.3f)
    }

    // ---- Soft focus ------------------------------------------------------------------------------------------------

    private fun softFocus(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val radius = e.v("radius", us)
        o.softAmt = max(o.softAmt, e.v("diff", us) * i); o.softR = 0.01f + radius * 0.05f
        o.softDetail = e.v("detail", us); o.softHi = e.v("keepHi", us)
        val glow = e.v("glow", us) * i
        if (glow > 0f) { o.glow = max(o.glow, glow); o.glowR = o.softR * 0.8f; o.glowThr = 0.62f; o.glowKnee = 0.3f; o.glowR3 = 1f; o.glowG3 = 0.95f; o.glowB3 = 0.9f }
        val halo = e.v("halo", us) * i
        if (halo > 0f) { o.halo = max(o.halo, halo * 0.8f); o.haloR = o.softR * 0.7f; o.haloThr = 0.6f; o.haloR3 = 1f; o.haloG3 = 0.6f; o.haloB3 = 0.35f }
        o.contrast = max(o.contrast, e.v("contrast", us) * i * 0.5f)
        val edge = e.v("edge", us) * i
        if (edge > 0f) { o.edgeBlur = max(o.edgeBlur, edge); o.blurMax = max(o.blurMax, 0.012f) }
    }

    // ---- Probe -----------------------------------------------------------------------------------------------------

    private fun probe(e: LensEffect, us: Long, env: LensEnv, s: LensState, o: LensOptics) {
        val i = e.v("intensity", us)
        val f0 = focusOf(e, us, s, env)
        val fx = f0.x; val fy = f0.y
        val dist = e.v("dist", us)
        if (i > 0f) { s.fish = true; s.fishMode = 4; s.fishTh = lerp(0.2f, 1.25f, e.v("fov", us) * i) * (0.7f + 0.6f * dist) }
        s.k1 += e.v("barrel", us) * 0.7f * i
        magnify(s, env, fx, fy, lerp(1f, e.v("mag", us), i))
        // Near things loom and the background shrinks: a dolly-in with the zoom pulled out.
        perspective(s, env, -e.v("persp", us) * i * 0.45f, 9f, fx, fy, dist * 0.15f, 0.25f)
        // Magnify by as much as the background shrinks, so it still fills the frame and the subject looms larger instead.
        if (s.dolly != 0 && s.du < 0f) magnify(s, env, fx, fy, (1f + s.du / s.dBgRel) / (1f + s.du))
        val dof = e.v("dof", us) * i
        if (dof > 0f && !f0.off) {
            val d = f0.d
            o.roundFocus(fx, fy, 0.2f, 0.2f, 0.7f)
            if (d != null) o.depthFocus(d, 0.05f + 0.1f * (1f - dof), lerp(0.1f, 0.5f, e.v("fall", us))) else o.mode = 3
            o.blurMax = max(o.blurMax, dof * 0.04f); o.boost = max(o.boost, 0.3f)
        }
        o.edgeBlur = max(o.edgeBlur, e.v("edge", us) * i)
        if (o.edgeBlur > 0f) o.blurMax = max(o.blurMax, 0.012f)
    }
}
