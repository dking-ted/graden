package com.graden.editor

import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.ceil

// Camera and lens effects: what a clip carries (effects, their values and keyframes, saved with the project) and how
// those become one set of numbers for a given moment ([LensEval]). The picture itself is made by [LensGl], in the
// preview and in the export alike, from these same numbers.

/** A keyframe of one lens value; [us] is source time, so it stays on its picture through any trim, move or split. */
data class LensKey(val us: Long, val v: Float)

/** One adjustable value: steady ([base]), or animated by [keys], joined smoothly. */
data class LensParam(val base: Float, val keys: List<LensKey> = emptyList()) {
    fun at(us: Long): Float {
        if (keys.isEmpty()) return base
        if (us <= keys.first().us) return keys.first().v
        if (us >= keys.last().us) return keys.last().v
        var i = 0
        while (i + 1 < keys.size && keys[i + 1].us <= us) i++
        val a = keys[i]; val b = keys[i + 1]
        val t = ((us - a.us).toFloat() / (b.us - a.us).coerceAtLeast(1L)).coerceIn(0f, 1f)
        return a.v + (b.v - a.v) * (t * t * (3f - 2f * t))
    }

    fun hasKeyNear(us: Long) = keys.any { abs(it.us - us) <= NEAR_US }
    fun withKey(us: Long, v: Float): LensParam = copy(keys = (keys.filter { abs(it.us - us) > NEAR_US } + LensKey(us, v)).sortedBy { it.us })
    fun withoutKey(us: Long): LensParam = copy(keys = keys.filter { abs(it.us - us) > NEAR_US })

    /** Moving a control: a steady value changes; an animated one gets (or moves) a keyframe at [us]. */
    fun set(us: Long, v: Float): LensParam = if (keys.isEmpty()) copy(base = v) else withKey(us, v)

    companion object { const val NEAR_US = 40_000L }
}

/** A control of an effect. Choices are stored as the index; times as seconds of source time. */
class LensSpec(
    val key: String, val label: String, val min: Float, val max: Float, val def: Float,
    val digits: Int = 2, val unit: String = "", val choices: List<String>? = null, val time: Boolean = false,
) {
    val keyable: Boolean get() = choices == null && !time
}

class LensKind(val id: String, val title: String, val group: String, val blurb: String, val specs: List<LensSpec>) {
    fun spec(key: String): LensSpec? = specs.firstOrNull { it.key == key }
}

object LensKinds {
    private fun f(key: String, label: String, min: Float, max: Float, def: Float, digits: Int = 2, unit: String = "") = LensSpec(key, label, min, max, def, digits, unit)
    private fun c(key: String, label: String, choices: List<String>, def: Int = 0) = LensSpec(key, label, 0f, (choices.size - 1).toFloat(), def.toFloat(), 0, "", choices)
    private fun t(key: String, label: String) = LensSpec(key, label, 0f, 0f, 0f, 2, "s", null, true)
    private val EDGES = listOf("Hide edges", "Mirror edges")

    const val GROUP_LENS = "Lens"
    const val GROUP_CAMERA = "Camera movement"

    val ALL: List<LensKind> = listOf(
        LensKind("dolly", "Dolly zoom", GROUP_LENS, "The Hitchcock vertigo effect: the subject keeps its size while the background swells or shrinks.", listOf(
            c("dollyDir", "Dolly", listOf("In", "Out")), c("zoomDir", "Zoom", listOf("Out", "In")),
            f("intensity", "Zoom intensity", 0f, 1.5f, 0.7f), f("match", "Subject lock", 0f, 1.5f, 1f),
            f("subjX", "Subject X", 0f, 1f, 0.5f), f("subjY", "Subject Y", 0f, 1f, 0.5f), f("radius", "Subject area", 0.05f, 0.6f, 0.2f),
            f("focal", "Focal length", 14f, 200f, 35f, 0, "mm"), f("bgDist", "Background distortion", 0f, 1f, 0.25f),
            f("blur", "Motion blur", 0f, 1f, 0.3f),
            c("auto", "Animate", listOf("Off", "On"), 1), t("start", "Starts at"), f("speed", "Effect speed", 0.1f, 4f, 1f), f("smooth", "Smoothness", 0f, 1f, 0.7f),
        )),
        LensKind("fisheye", "Fisheye", GROUP_LENS, "A wide, bulging view; the centre swells and the edges curl away.", listOf(
            c("mode", "Mode", listOf("Circular", "Full frame", "Ultra-wide", "Barrel"), 1),
            f("strength", "Distortion", 0f, 1f, 0.7f), f("fov", "Field of view", 60f, 220f, 140f, 0, "°"),
            f("cx", "Centre X", 0f, 1f, 0.5f), f("cy", "Centre Y", 0f, 1f, 0.5f),
            f("hd", "Horizontal", 0f, 1.5f, 1f), f("vd", "Vertical", 0f, 1.5f, 1f),
            f("edge", "Edge stretching", -0.5f, 1f, 0f), f("vig", "Vignette", 0f, 1f, 0.35f), f("ca", "Chromatic aberration", 0f, 1f, 0.15f),
        )),
        LensKind("barrel", "Barrel distortion", GROUP_LENS, "Straight lines bow outward, like a wide lens.", listOf(
            f("amount", "Amount", 0f, 1f, 0.4f), f("cx", "Centre X", 0f, 1f, 0.5f), f("cy", "Centre Y", 0f, 1f, 0.5f), f("fit", "Fill frame", 0f, 1f, 1f),
        )),
        LensKind("pincushion", "Pincushion distortion", GROUP_LENS, "Straight lines bow inward, like a long lens.", listOf(
            f("amount", "Amount", 0f, 1f, 0.4f), f("cx", "Centre X", 0f, 1f, 0.5f), f("cy", "Centre Y", 0f, 1f, 0.5f), f("fit", "Fill frame", 0f, 1f, 1f),
        )),
        LensKind("perspective", "Perspective warp", GROUP_LENS, "Tilts the picture in depth, as if the camera stood to one side.", listOf(
            f("tiltX", "Horizontal tilt", -45f, 45f, 12f, 0, "°"), f("tiltY", "Vertical tilt", -45f, 45f, 0f, 0, "°"), f("fit", "Fill frame", 0f, 1f, 1f),
        )),
        LensKind("breathing", "Lens breathing", GROUP_LENS, "The picture swells and shrinks as focus is pulled. Animate Focus.", listOf(
            f("focus", "Focus distance", 0f, 1f, 0.5f), f("amount", "Breathing", 0f, 1f, 0.5f),
        )),
        LensKind("vignette", "Lens vignette", GROUP_LENS, "Darker corners, soft or like a real lens.", listOf(
            f("amount", "Amount", 0f, 1f, 0.5f), f("size", "Size", 0f, 1f, 0.4f), f("feather", "Feather", 0f, 1f, 0.6f), f("round", "Roundness", 0f, 1f, 0.7f),
            c("style", "Style", listOf("Soft", "Natural")), f("cx", "Centre X", 0f, 1f, 0.5f), f("cy", "Centre Y", 0f, 1f, 0.5f),
        )),
        LensKind("aberration", "Chromatic aberration", GROUP_LENS, "Colour fringes at high-contrast edges, growing toward the corners.", listOf(
            f("amount", "Amount", 0f, 1f, 0.4f), c("style", "Style", listOf("Radial", "Linear")), f("angle", "Direction", 0f, 360f, 0f, 0, "°"),
        )),
        LensKind("lensblur", "Lens blur", GROUP_LENS, "A soft, round blur of the whole picture, with bright points blooming.", listOf(
            f("radius", "Radius", 0f, 1f, 0.3f), f("boost", "Highlight boost", 0f, 1f, 0.35f), f("edge", "Edge softness", 0f, 1f, 0f), c("shape", "Shape", listOf("Round", "Hexagon")),
        )),
        LensKind("shake", "Camera shake", GROUP_CAMERA, "Quick, sharp jolts of the camera.", listOf(
            f("intensity", "Intensity", 0f, 1f, 0.5f), f("speed", "Speed", 0.1f, 4f, 1f), f("dir", "Direction", 0f, 360f, 20f, 0, "°"),
            f("spread", "Across", 0f, 1f, 0.6f), f("roll", "Rotation", 0f, 1f, 0.35f), f("blur", "Motion blur", 0f, 1f, 0.3f),
            c("edges", "Edges", EDGES), f("seed", "Pattern", 0f, 99f, 7f, 0),
        )),
        LensKind("handheld", "Handheld camera", GROUP_CAMERA, "A slow, living sway, like a person holding the camera.", listOf(
            f("intensity", "Intensity", 0f, 1f, 0.5f), f("speed", "Speed", 0.1f, 3f, 0.6f), f("dir", "Direction", 0f, 360f, 0f, 0, "°"),
            f("sway", "Sway", 0f, 1f, 0.5f), f("blur", "Motion blur", 0f, 1f, 0.15f), c("edges", "Edges", EDGES), f("seed", "Pattern", 0f, 99f, 3f, 0),
        )),
        LensKind("crash", "Crash zoom", GROUP_CAMERA, "A sudden, fast zoom to a point.", listOf(
            t("at", "Starts at"), f("duration", "Duration", 0.05f, 1.5f, 0.18f, 2, "s"), f("amount", "Zoom", 1.2f, 4f, 1.9f, 2, "×"),
            c("dirZ", "Direction", listOf("In", "Out")), f("hold", "Hold", 0f, 5f, 0.6f, 2, "s"), c("ret", "After", listOf("Stay", "Snap back"), 1),
            f("blur", "Motion blur", 0f, 1f, 0.7f), f("cx", "Zoom to X", 0f, 1f, 0.5f), f("cy", "Zoom to Y", 0f, 1f, 0.5f),
        )),
        LensKind("whip", "Whip pan", GROUP_CAMERA, "A fast swing of the camera, smeared by motion.", listOf(
            t("at", "Starts at"), f("duration", "Duration", 0.05f, 1.5f, 0.3f, 2, "s"), f("distance", "Distance", 0.2f, 3f, 1.3f, 2, " screens"),
            f("dir", "Direction", 0f, 360f, 0f, 0, "°"), c("phase", "Swing", listOf("In (arrives)", "Out (leaves)")), f("blur", "Motion blur", 0f, 1f, 0.85f),
        )),
        LensKind("dutch", "Dutch angle", GROUP_CAMERA, "Tilts the horizon. Animate Angle for a rolling camera.", listOf(
            f("angle", "Angle", -45f, 45f, 12f, 1, "°"), c("edges", "Edges", EDGES),
        )),
        LensKind("rolling", "Rolling shutter", GROUP_CAMERA, "Fast movement leans and wobbles, as a phone sensor records it line by line.", listOf(
            f("amount", "Amount", 0f, 1f, 0.5f), c("scan", "Scan", listOf("Top to bottom", "Bottom to top", "Left to right", "Right to left")),
            f("speed", "Camera speed", 0f, 3f, 1f), f("dir", "Direction", 0f, 360f, 0f, 0, "°"), f("wobble", "Wobble", 0f, 1f, 0.2f),
            c("couple", "Movement from", listOf("This only", "Also camera effects"), 1),
        )),
    )
    val byId: Map<String, LensKind> = ALL.associateBy { it.id }

    /** A new effect with its usual values; times start at the playhead ([srcNowUs]) or the clip's start ([inUs]). */
    fun create(id: String, srcNowUs: Long, inUs: Long): LensEffect {
        val kind = byId[id] ?: return LensEffect(id)
        val p = HashMap<String, LensParam>()
        for (s in kind.specs) if (s.time) p[s.key] = LensParam(if (s.key == "start") inUs / 1e6f else srcNowUs / 1e6f)
        return LensEffect(id, true, p)
    }
}

/** One effect on a clip: its [kind], whether it is [on], and the values it differs from the defaults in. */
data class LensEffect(val kind: String, val on: Boolean = true, val p: Map<String, LensParam> = emptyMap()) {
    fun param(key: String): LensParam = p[key] ?: LensParam(LensKinds.byId[kind]?.spec(key)?.def ?: 0f)
    fun v(key: String, us: Long): Float = param(key).at(us)
    fun with(key: String, np: LensParam): LensEffect = copy(p = p + (key to np))
    val animated: Boolean get() = p.values.any { it.keys.isNotEmpty() }

    fun toJson(): JSONObject = JSONObject().put("k", kind).put("on", on).put("p", JSONObject().apply {
        for ((k, v) in p) put(k, JSONObject().put("b", v.base.toDouble()).apply {
            if (v.keys.isNotEmpty()) put("k", JSONArray().apply { v.keys.forEach { put(JSONArray().put(it.us).put(it.v.toDouble())) } })
        })
    })

    companion object {
        fun fromJson(o: JSONObject): LensEffect? {
            val kind = o.optString("k").ifEmpty { return null }
            val pj = o.optJSONObject("p")
            val p = HashMap<String, LensParam>()
            if (pj != null) for (k in pj.keys()) {
                val j = pj.optJSONObject(k) ?: continue
                val ka = j.optJSONArray("k")
                val keys = if (ka == null) emptyList() else (0 until ka.length()).mapNotNull { i ->
                    ka.optJSONArray(i)?.let { LensKey(it.optLong(0), it.optDouble(1).toFloat()) }
                }.sortedBy { it.us }
                p[k] = LensParam(j.optDouble("b").toFloat(), keys)
            }
            return LensEffect(kind, o.optBoolean("on", true), p)
        }
    }
}

/** The camera and lens effects on a clip. Each kind appears once. */
data class Lens(val fx: List<LensEffect> = emptyList(), val on: Boolean = true) {
    val active: Boolean get() = on && fx.any { it.on }
    fun get(kind: String): LensEffect? = fx.firstOrNull { it.kind == kind }
    fun put(e: LensEffect): Lens = if (get(e.kind) == null) copy(fx = fx + e) else copy(fx = fx.map { if (it.kind == e.kind) e else it })
    fun remove(kind: String): Lens = copy(fx = fx.filter { it.kind != kind })
    fun toJson(): JSONObject = JSONObject().put("on", on).put("fx", JSONArray().apply { fx.forEach { put(it.toJson()) } })

    companion object {
        fun fromJson(o: JSONObject?): Lens? {
            if (o == null) return null
            val a = o.optJSONArray("fx") ?: return null
            val fx = (0 until a.length()).mapNotNull { a.optJSONObject(it)?.let(LensEffect::fromJson) }.filter { LensKinds.byId.containsKey(it.kind) }
            return if (fx.isEmpty()) null else Lens(fx, o.optBoolean("on", true))
        }
    }
}

/** A clip's depth map for one frame (larger = nearer), from Cinema's analysis; rows run top to bottom. */
class LensDepth(val values: FloatArray, val w: Int, val h: Int) {
    /** The depth around a point (picture coordinates, 0..1, y down): the mean of a small patch. */
    fun around(x: Float, y: Float, radius: Float): Float {
        val r = max(1, (radius * 0.25f * w).toInt())
        val cx = (x * (w - 1)).toInt(); val cy = (y * (h - 1)).toInt()
        var sum = 0f; var n = 0
        var dy = -r
        while (dy <= r) {
            var dx = -r
            while (dx <= r) {
                val xx = (cx + dx).coerceIn(0, w - 1); val yy = (cy + dy).coerceIn(0, h - 1)
                sum += values[yy * w + xx]; n++
                dx += max(1, r / 3)
            }
            dy += max(1, r / 3)
        }
        return if (n == 0) 0.5f else sum / n
    }
}

/** What the evaluation needs to know about the clip and the frame. */
class LensEnv(val aspect: Float, val depth: LensDepth?, val maxTapsScale: Float = 1f)

/** Everything the lens pass needs for one moment, in the units the shader uses (picture height = 1; y runs down). */
class LensState {
    @JvmField var aspect = 1f
    // The camera: scale, roll (radians), shift.
    @JvmField var zoom = 1f; @JvmField var roll = 0f; @JvmField var tx = 0f; @JvmField var ty = 0f
    @JvmField var mirror = false
    // Perspective (the two keystone slopes).
    @JvmField var persX = 0f; @JvmField var persY = 0f
    // Radial lens: polynomial (barrel positive, pincushion negative) and its fill, then the fisheye.
    @JvmField var k1 = 0f; @JvmField var kFit = 1f
    @JvmField var fish = false; @JvmField var fishMode = 1; @JvmField var fishTh = 0.8f
    @JvmField var fishCx = 0.5f; @JvmField var fishCy = 0.5f; @JvmField var fishH = 1f; @JvmField var fishV = 1f; @JvmField var fishEdge = 0f
    // Rolling shutter.
    @JvmField var rsx = 0f; @JvmField var rsy = 0f; @JvmField var rsAxis = 0; @JvmField var wob = 0f; @JvmField var wobPhase = 0f
    // Dolly zoom: 0 none, 1 two-dimensional approximation, 2 depth-aware.
    @JvmField var dolly = 0; @JvmField var du = 0f; @JvmField var dc = 1f; @JvmField var dK = 6f; @JvmField var dSub = 0.5f
    @JvmField var dBgRel = 2.4f; @JvmField var dDist = 0f; @JvmField var dR = 0.2f; @JvmField var dPx = 0.5f; @JvmField var dPy = 0.5f
    // Colour and light.
    @JvmField var ca = 0f; @JvmField var caLinear = false; @JvmField var caAx = 0f; @JvmField var caAy = 0f
    @JvmField var vigA = 0f; @JvmField var vigSize = 0.4f; @JvmField var vigFeather = 0.6f; @JvmField var vigRound = 0.7f; @JvmField var vigNatural = false
    @JvmField var vigCx = 0.5f; @JvmField var vigCy = 0.5f
    // Blurs: the disc (height units), the motion smear (picture coordinates), the zoom smear about a point.
    @JvmField var blurR = 0f; @JvmField var blurBoost = 0f; @JvmField var blurEdge = 0f; @JvmField var blurHex = false
    @JvmField var mx = 0f; @JvmField var my = 0f
    @JvmField var zblur = 0f; @JvmField var zpx = 0.5f; @JvmField var zpy = 0.5f
    @JvmField var taps = 1

    /** True when the picture would come out exactly as it went in. */
    val identity: Boolean get() = zoom == 1f && roll == 0f && tx == 0f && ty == 0f && persX == 0f && persY == 0f && k1 == 0f && !fish && rsx == 0f && rsy == 0f &&
        wob == 0f && dolly == 0 && ca == 0f && vigA == 0f && blurR == 0f && mx == 0f && my == 0f && zblur == 0f
}

object LensEval {
    // ---- noise: smooth, repeatable, the same in the preview and the export -------------------------------------------

    private fun hash(i: Int): Float {
        var x = i * 374761393 + 668265263
        x = (x xor (x ushr 13)) * 1274126177.toInt()
        x = x xor (x ushr 16)
        return (x and 0xffff) / 32767.5f - 1f
    }

    private fun vnoise(x: Double): Float {
        val fl = floor(x); val i = fl.toInt(); val f = (x - fl).toFloat()
        val u = f * f * (3f - 2f * f)
        return hash(i) * (1f - u) + hash(i + 1) * u
    }

    private fun fbm(x: Double): Float = (vnoise(x) + 0.5f * vnoise(x * 2.17 + 11.3) + 0.25f * vnoise(x * 4.63 + 31.7)) / 1.75f

    private fun smooth(t: Float): Float { val c = t.coerceIn(0f, 1f); return c * c * (3f - 2f * c) }
    private fun rad(deg: Float) = Math.toRadians(deg.toDouble()).toFloat()

    // ---- the camera's pose: shift (height units), roll (radians) and ln(zoom), from every movement effect ------------

    private class Pose { var dx = 0f; var dy = 0f; var roll = 0f; var lnz = 0f }

    private fun shake(e: LensEffect, us: Long, handheld: Boolean, o: Pose) {
        val inten = e.v("intensity", us); val sp = e.v("speed", us); val seed = e.v("seed", us)
        val x = us / 1e6 * sp * (if (handheld) 1.4 else 9.0) + seed * 17.31
        val a = rad(e.v("dir", us)); val ca = cos(a); val sa = sin(a)
        val amp = inten * (if (handheld) 0.022f else 0.035f)
        val spread = if (handheld) 0.8f else e.v("spread", us)
        val d0x = fbm(x) * amp; val d0y = fbm(x + 71.7) * amp * spread
        o.dx += d0x * ca - d0y * sa; o.dy += d0x * sa + d0y * ca
        o.roll += fbm(x + 143.3) * (if (handheld) inten * e.v("sway", us) * 0.02f else inten * e.v("roll", us) * 0.06f)
        if (handheld) o.lnz += fbm(x * 0.7 + 211.9) * inten * e.v("sway", us) * 0.012f
    }

    private fun whip(e: LensEffect, us: Long, aspect: Float, o: Pose) {
        val at = (e.v("at", us) * 1e6).toLong(); val dur = (max(e.v("duration", us), 0.02f) * 1e6f).toLong()
        val u = ((us - at).toFloat() / dur).coerceIn(0f, 1f)
        val ease = if (u < 0.5f) 8f * u * u * u * u else 1f - 8f * (1f - u).pow(4)
        val f = if (e.v("phase", us) < 0.5f) 1f - ease else ease
        val a = rad(e.v("dir", us)); val d = e.v("distance", us) * f
        o.dx += cos(a) * d * aspect; o.dy += sin(a) * d
    }

    private fun crash(e: LensEffect, us: Long, o: Pose) {
        val at = (e.v("at", us) * 1e6).toLong(); val dur = (max(e.v("duration", us), 0.02f) * 1e6f).toLong()
        val hold = (e.v("hold", us) * 1e6f).toLong()
        val u = ((us - at).toFloat() / dur).coerceIn(0f, 1f)
        var l = ln(max(e.v("amount", us), 1.01f)) * (if (e.v("dirZ", us) < 0.5f) 1f else -1f) * (1f - (1f - u).pow(4))
        if (e.v("ret", us) >= 0.5f) {
            val back = (us - at - dur - hold).toFloat() / (dur * 0.7f)
            if (back > 0f) l *= 1f - smooth(back)
        }
        o.lnz += l
    }

    /** Progress of the dolly zoom, 0..1. */
    private fun dollyP(e: LensEffect, us: Long): Float {
        if (e.v("auto", us) < 0.5f) return 1f
        val tau = (((us / 1e6) - e.v("start", us)) * e.v("speed", us) / 3.0).toFloat().coerceIn(0f, 1f)
        return tau + (smooth(tau) - tau) * e.v("smooth", us)
    }

    private fun dollyU(e: LensEffect, us: Long): Float {
        val p = dollyP(e, us); val inten = e.v("intensity", us)
        return if (e.v("dollyDir", us) < 0.5f) -(inten * 0.55f * p).coerceAtMost(0.8f) else inten * 0.9f * p
    }

    private fun dollyC(e: LensEffect, us: Long): Float {
        val inward = e.v("dollyDir", us) < 0.5f; val zoomIn = e.v("zoomDir", us) >= 0.5f
        return e.v("match", us) * (if (inward != zoomIn) 1f else -1f)
    }

    private fun dollyK(e: LensEffect, us: Long) = 1f + 220f / e.v("focal", us).coerceAtLeast(10f)

    /** ln of how much the background of a dolly zoom is magnified at [us]. */
    private fun dollyBgLn(e: LensEffect, us: Long): Float {
        val u = dollyU(e, us); val c = dollyC(e, us); val zr = sqrt(dollyK(e, us))
        return (c * ln(1f + u) - ln(1f + u / zr))
    }

    private fun pose(lens: Lens, us: Long, aspect: Float, o: Pose) {
        for (e in lens.fx) {
            if (!e.on) continue
            when (e.kind) {
                "shake" -> shake(e, us, false, o)
                "handheld" -> shake(e, us, true, o)
                "whip" -> whip(e, us, aspect, o)
                "crash" -> crash(e, us, o)
                "dutch" -> o.roll += rad(e.v("angle", us))
                "breathing" -> o.lnz += (0.5f - e.v("focus", us)) * 2f * 0.10f * e.v("amount", us)
            }
        }
    }

    /** How big a picture shown rotated by [roll] and shifted by up to [shift] must be to still cover the frame. */
    private fun cover(roll: Float, shift: Float, aspect: Float): Float {
        val big = max(aspect, 1f / aspect)
        return (cos(abs(roll)) + sin(abs(roll)) * big) * (1f + 2f * shift * max(1f, 1f / aspect))
    }

    fun state(lens: Lens, us: Long, env: LensEnv): LensState {
        val s = LensState()
        val aspect = env.aspect
        s.aspect = aspect
        // Pose now, and a hair either side, for the movement's speed (motion blur, rolling shutter).
        val h = 8_333L
        val now = Pose(); pose(lens, us, aspect, now)
        var mirror = false
        var fitShift = 0f; var fitRoll = 0f
        var shutterMx = 0f; var shutterMy = 0f; var zl = 0f
        for (e in lens.fx) {
            if (!e.on) continue
            val inten = e.v("intensity", us)
            when (e.kind) {
                "shake" -> { if (e.v("edges", us) < 0.5f) { fitShift += inten * 0.035f * (1f + e.v("spread", us)); fitRoll += inten * e.v("roll", us) * 0.06f } else mirror = true }
                "handheld" -> { if (e.v("edges", us) < 0.5f) { fitShift += inten * 0.022f * 1.8f; fitRoll += inten * e.v("sway", us) * 0.02f } else mirror = true }
                "dutch" -> if (e.v("edges", us) >= 0.5f) mirror = true
                "whip", "crash", "dolly" -> mirror = true
            }
        }
        val dutchRoll = lens.get("dutch")?.takeIf { it.on }?.let { rad(it.v("angle", us)) } ?: 0f
        s.mirror = mirror
        s.roll = now.roll
        s.tx = now.dx; s.ty = now.dy
        var zoom = exp(now.lnz)
        val fit = if (fitShift > 0f || fitRoll > 0f) cover(fitRoll, fitShift, aspect) else 1f
        val dutchFit = if (lens.get("dutch")?.let { it.on && it.v("edges", us) < 0.5f } == true) cover(dutchRoll, 0f, aspect) else 1f
        zoom *= max(fit, dutchFit)

        // Motion blur and rolling shutter follow how fast the camera moves.
        val a = Pose(); val b = Pose()
        pose(lens, us - h, aspect, a); pose(lens, us + h, aspect, b)
        val inv = 1f / (2f * h / 1e6f)
        val vx = (b.dx - a.dx) * inv; val vy = (b.dy - a.dy) * inv
        for (e in lens.fx) {
            if (!e.on) continue
            val blur = if (e.kind in BLURRY) e.v("blur", us) else 0f
            if (blur <= 0f) continue
            // Each effect's own movement, times its own shutter.
            val pa = Pose(); val pb = Pose()
            val lone = Lens(listOf(e))
            pose(lone, us - h, aspect, pa); pose(lone, us + h, aspect, pb)
            val shut = when (e.kind) { "shake" -> 1f / 24f; "handheld" -> 1f / 24f; "whip" -> 1f / 9f; "crash" -> 1f / 12f; else -> 0f } * blur
            shutterMx += (pb.dx - pa.dx) * inv * shut; shutterMy += (pb.dy - pa.dy) * inv * shut
            zl += (pb.lnz - pa.lnz) * inv * shut
            if (e.kind == "crash") { s.zpx = e.v("cx", us); s.zpy = e.v("cy", us) }
        }
        s.mx = shutterMx / aspect; s.my = shutterMy
        s.zblur = zl

        // Lens distortion.
        lens.get("barrel")?.takeIf { it.on }?.let { e -> s.k1 += e.v("amount", us) * 0.9f; s.kFit = e.v("fit", us); s.fishCx = e.v("cx", us); s.fishCy = e.v("cy", us) }
        lens.get("pincushion")?.takeIf { it.on }?.let { e -> s.k1 -= e.v("amount", us) * 0.35f; s.kFit = e.v("fit", us); s.fishCx = e.v("cx", us); s.fishCy = e.v("cy", us) }
        lens.get("fisheye")?.takeIf { it.on }?.let { e ->
            val mode = e.v("mode", us).toInt().coerceIn(0, 3)
            val str = e.v("strength", us)
            s.fishCx = e.v("cx", us); s.fishCy = e.v("cy", us)
            if (mode == 3) { s.k1 += str * 1.1f; s.kFit = 1f }
            else {
                s.fish = str > 0.001f; s.fishMode = mode
                val limit = if (mode == 2) 1.15f else 1.45f
                s.fishTh = (rad(e.v("fov", us)) / 2f * str).coerceIn(0.03f, limit)
                s.fishH = e.v("hd", us); s.fishV = e.v("vd", us); s.fishEdge = e.v("edge", us)
            }
            val v = e.v("vig", us); if (v > 0f) { s.vigA = max(s.vigA, v); s.vigSize = 0.35f; s.vigFeather = 0.7f; s.vigRound = 0.5f }
            val c = e.v("ca", us); if (c > 0f) s.ca = max(s.ca, c * 0.012f)
        }
        lens.get("perspective")?.takeIf { it.on }?.let { e ->
            s.persX = kotlin.math.tan(rad(e.v("tiltX", us))) * 0.8f; s.persY = kotlin.math.tan(rad(e.v("tiltY", us))) * 0.8f
            val f = e.v("fit", us)
            zoom *= 1f + f * 0.5f * (abs(s.persX) * aspect + abs(s.persY)) / (1f - 0.5f * (abs(s.persX) * aspect + abs(s.persY))).coerceAtLeast(0.25f)
        }
        s.zoom = zoom

        // Rolling shutter: the lean follows the camera's speed.
        lens.get("rolling")?.takeIf { it.on }?.let { e ->
            val amount = e.v("amount", us)
            val dir = rad(e.v("dir", us)); val own = e.v("speed", us) * 0.5f
            var sx = cos(dir) * own; var sy = sin(dir) * own
            if (e.v("couple", us) >= 0.5f) { sx += vx; sy += vy }
            val readout = amount * 0.035f
            val scan = e.v("scan", us).toInt().coerceIn(0, 3)
            s.rsAxis = if (scan < 2) 0 else 1
            val sign = if (scan == 0 || scan == 2) 1f else -1f
            s.rsx = sx * readout * sign; s.rsy = sy * readout * sign
            s.wob = e.v("wobble", us) * amount * 0.012f
            s.wobPhase = (us / 1e6f * 11f) % 6.2831855f
        }

        // Colour and light.
        lens.get("aberration")?.takeIf { it.on }?.let { e ->
            s.ca = max(s.ca, e.v("amount", us) * 0.02f)
            s.caLinear = e.v("style", us) >= 0.5f
            val ang = rad(e.v("angle", us)); s.caAx = cos(ang) / aspect; s.caAy = sin(ang)
        }
        lens.get("vignette")?.takeIf { it.on }?.let { e ->
            s.vigA = max(s.vigA, e.v("amount", us)); s.vigSize = e.v("size", us); s.vigFeather = e.v("feather", us); s.vigRound = e.v("round", us)
            s.vigNatural = e.v("style", us) >= 0.5f; s.vigCx = e.v("cx", us); s.vigCy = e.v("cy", us)
        }
        lens.get("lensblur")?.takeIf { it.on }?.let { e ->
            s.blurR = e.v("radius", us) * 0.035f; s.blurBoost = e.v("boost", us); s.blurEdge = e.v("edge", us); s.blurHex = e.v("shape", us) >= 0.5f
        }

        // Dolly zoom: the subject keeps its size; the rest scales with how far away it is.
        lens.get("dolly")?.takeIf { it.on }?.let { e ->
            val depth = env.depth
            s.dolly = if (depth != null) 2 else 1
            s.du = dollyU(e, us); s.dc = dollyC(e, us); s.dK = dollyK(e, us)
            s.dPx = e.v("subjX", us); s.dPy = e.v("subjY", us); s.dR = e.v("radius", us)
            s.dBgRel = sqrt(s.dK); s.dDist = e.v("bgDist", us)
            s.dSub = depth?.around(s.dPx, s.dPy, s.dR) ?: 0.5f
            val bl = e.v("blur", us)
            if (bl > 0f) {
                val la = dollyBgLn(e, us - h); val lb = dollyBgLn(e, us + h)
                zl += (lb - la) * inv * (1f / 8f) * bl
                s.zblur = zl; s.zpx = s.dPx; s.zpy = s.dPy
            }
        }
        // How many samples the blurs need (more for longer smears; fewer when asked to save work).
        val ext = max(s.blurR, max(abs(s.mx), max(abs(s.my), abs(s.zblur) * 0.5f)))
        var taps = 1
        if (ext > 0.0006f) taps = ceil(ext * 900f).toInt().coerceIn(6, 24)
        if (s.blurR > 0.0006f) taps = max(taps, 16)
        s.taps = if (taps <= 1) 1 else max(4, (taps * env.maxTapsScale).toInt())
        return s
    }

    private val BLURRY = setOf("shake", "handheld", "whip", "crash")
}
