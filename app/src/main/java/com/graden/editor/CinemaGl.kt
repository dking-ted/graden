package com.graden.editor

import android.content.Context
import android.opengl.GLES20
import android.opengl.GLES30
import com.graden.editor.cinema.GlRenderer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * Cinema's picture, shared by the preview and export: Depth Studio's dof.frag, one pass, on the frame as it comes in and
 * before the grade. While the picture moves it runs smaller and with fewer samples; a frame that holds still, and export,
 * get the full render.
 */
class CinemaGl(private val context: Context) {
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(32).order(ByteOrder.nativeOrder()).asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }
    private var prog = 0
    private var failed = false
    private var depthTex = 0; private var fgTex = 0
    private var outTex = 0; private var outFbo = 0; private var outW = 0; private var outH = 0
    private var loaded: Any? = null
    private var loadedIndex = -1
    private var lastUs = Long.MIN_VALUE
    /** Weaker phones get a cheaper preview and bounded draws; see cinema/Tier.java. Read each frame so the switch takes effect at once. */
    private val light get() = com.graden.editor.cinema.Tier.light(context)
    /** True when the quicker shader (sample positions from a table) built; false when the original one is in use. */
    private var useTable = false
    private var tableTex = 0
    private var tableKey = ""

    private fun program(): Int {
        if (prog != 0 || failed) return prog
        fun asset(n: String) = context.assets.open("cinema/$n").use { String(it.readBytes()) }
        // The one change from dof.frag: Graden's frames arrive in either row order, and the result keeps that order.
        val base = asset("dof.frag")
            .replace("uniform int uPortrait,", "uniform int uTop;\nuniform int uPortrait,")
            // Preview-only views: the depth map with the focus plane marked in gold, and what stays sharp lit over a dimmed picture.
            .replace("if(uShowDepth==1){frag=vec4(vec3(d),1);return;}", "if(uShowDepth==1){frag=vec4(mix(vec3(d),vec3(.96,.77,.32),.9*(1.-smoothstep(.006,.016,abs(d-uFocus)))),1);return;}if(uShowDepth==2){float z=1.-smoothstep(.25,1.,coc(d));frag=vec4(mix(original*.3,mix(original,vec3(.96,.77,.32),.3),z),1);return;}")
            .replace("vec3 source(vec2 p){return texture(uImage,vec2(p.x,1.-p.y)).rgb;}", "vec3 source(vec2 p){return texture(uImage,vec2(p.x,uTop==1?p.y:1.-p.y)).rgb;}")
            .replace("in vec2 uv;out vec4 frag;", "in vec2 vPos;out vec4 frag;\nvec2 uv;")
            .replace("void main(){\n", "void main(){\n uv=vec2(vPos.x,uTop==1?vPos.y:1.-vPos.y);\n")
        // Quicker variant first; if this phone's driver refuses it, the original goes in instead and nothing is lost but speed.
        val fast = tableVariant(base)
        var p = if (fast != null) link(fast) else 0
        useTable = p != 0
        if (p == 0) p = link(base)
        if (p == 0) failed = true
        prog = p
        return p
    }

    /**
     * The same picture with less arithmetic per pixel: every sample's position and its distance from the aperture's edge
     * depend only on the sample number, shape and rotation, so they come from a small table ([table]) instead of being
     * worked out with sin, cos and atan for every sample of every pixel. Null if dof.frag isn't the text this expects.
     */
    private fun tableVariant(base: String): String? {
        val edits = listOf(
            "uniform sampler2D uImage,uDepth,uForeground;" to "uniform sampler2D uImage,uDepth,uForeground;\nuniform highp sampler2D uTable;",
            "vec2 disk=aperture(i,count);" to "vec4 ta=texelFetch(uTable,ivec2(i,0),0),tb=texelFetch(uTable,ivec2(i,1),0);vec2 disk=ta.xy;",
            "rho=gauge(disk);" to "rho=ta.z;",
            "float fi=float(i)+.5,theta=fi*2.39996322973;vec2 off=sqrt(fi/float(count))*vec2(cos(theta),sin(theta))*searchR;" to "vec2 off=tb.xy*searchR;",
            "float g=gauge(off/radius);" to "float g=searchR*tb.z/radius;",
        )
        var out = base
        for ((was, now) in edits) {
            if (!out.contains(was)) return null
            out = out.replace(was, now)
        }
        return out
    }

    /** Compiles and links one fragment shader with the vertex shader; 0 (and a log line) if it fails. */
    private fun link(frag: String): Int {
        fun compile(type: Int, src: String): Int {
            val sh = GLES20.glCreateShader(type); GLES20.glShaderSource(sh, src); GLES20.glCompileShader(sh)
            val ok = IntArray(1); GLES20.glGetShaderiv(sh, GLES20.GL_COMPILE_STATUS, ok, 0)
            if (ok[0] == 0) { android.util.Log.w("CinemaGl", GLES20.glGetShaderInfoLog(sh)); GLES20.glDeleteShader(sh); return 0 }
            return sh
        }
        val vs = compile(GLES20.GL_VERTEX_SHADER, "#version 300 es\nin vec2 aPosition;out vec2 vPos;void main(){vPos=aPosition*.5+.5;gl_Position=vec4(aPosition,0.,1.);}")
        val fs = compile(GLES20.GL_FRAGMENT_SHADER, frag)
        if (vs == 0 || fs == 0) { if (vs != 0) GLES20.glDeleteShader(vs); if (fs != 0) GLES20.glDeleteShader(fs); return 0 }
        val p = GLES20.glCreateProgram()
        GLES20.glAttachShader(p, vs); GLES20.glAttachShader(p, fs)
        GLES20.glBindAttribLocation(p, 0, "aPosition")
        GLES20.glLinkProgram(p)
        GLES20.glDeleteShader(vs); GLES20.glDeleteShader(fs)
        val ok = IntArray(1); GLES20.glGetProgramiv(p, GLES20.GL_LINK_STATUS, ok, 0)
        if (ok[0] == 0) { android.util.Log.w("CinemaGl", GLES20.glGetProgramInfoLog(p)); GLES20.glDeleteProgram(p); return 0 }
        return p
    }

    /**
     * Row 0: each sample's place on the aperture (x, y) and how far out it sits (z, 1 = the rim). Row 1: the same sample's
     * place in the search for blur coming from the foreground (x, y, unit offsets) and its distance from the rim (z).
     * These are dof.frag's aperture() and gauge() worked once, here, in double precision.
     */
    private fun table(count: Int, shape: Int, rotation: Float) {
        val key = "$count/$shape/$rotation"
        if (key == tableKey && tableTex != 0) return
        val rot = rotation.toDouble()
        fun rotate(x: Double, y: Double, a: Double): DoubleArray { val c = Math.cos(a); val sn = Math.sin(a); return doubleArrayOf(c * x - sn * y, sn * x + c * y) }
        fun gauge(x0: Double, y0: Double): Double {
            val r = rotate(x0, y0, -rot)
            var x = r[0]; var y = r[1]
            if (shape == 3) { x /= 0.7071068; y /= 1.4142136 }
            val len = Math.sqrt(x * x + y * y)
            if (shape == 1 || shape == 2) {
                val n = if (shape == 1) 6.0 else 8.0
                val sector = 2.0 * Math.PI / n
                val a = Math.atan2(y, x)
                val m = a - sector * Math.floor(a / sector)
                return len * Math.cos(m - Math.PI / n) / Math.cos(Math.PI / n)
            }
            return len
        }
        fun aperture(i: Int): DoubleArray {
            val fi = i + 0.5
            var x: Double; var y: Double
            if (shape == 1 || shape == 2) {
                val n = if (shape == 1) 6.0 else 8.0
                val blade = (i % n.toInt()).toDouble()
                val rr = Math.sqrt((Math.floor(i / n) + 0.5) / Math.ceil(count / n))
                val a0 = 2.0 * Math.PI * blade / n; val b0 = 2.0 * Math.PI * (blade + 1.0) / n
                val t = fi * 0.61803398875; val f = t - Math.floor(t)
                x = (Math.cos(a0) * (1.0 - f) + Math.cos(b0) * f) * rr
                y = (Math.sin(a0) * (1.0 - f) + Math.sin(b0) * f) * rr
            } else {
                val a0 = fi * 2.39996322973
                val rr = Math.sqrt(fi / count)
                x = rr * Math.cos(a0); y = rr * Math.sin(a0)
                if (shape == 3) { x *= 0.7071068; y *= 1.4142136 }
            }
            return rotate(x, y, rot)
        }
        val fb = ByteBuffer.allocateDirect(count * 2 * 16).order(ByteOrder.nativeOrder()).asFloatBuffer()
        for (i in 0 until count) {
            val d = aperture(i)
            fb.put(d[0].toFloat()); fb.put(d[1].toFloat()); fb.put(gauge(d[0], d[1]).toFloat()); fb.put(0f)
        }
        for (i in 0 until count) {
            val fi = i + 0.5
            val th = fi * 2.39996322973
            val rr = Math.sqrt(fi / count)
            val vx = rr * Math.cos(th); val vy = rr * Math.sin(th)
            fb.put(vx.toFloat()); fb.put(vy.toFloat()); fb.put(gauge(vx, vy).toFloat()); fb.put(0f)
        }
        fb.position(0)
        if (tableTex == 0) tableTex = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + TABLE_UNIT)
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tableTex)
        // Float tables can't be filtered: nearest, and the shader reads exact entries.
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
        GLES20.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, GLES30.GL_RGBA32F, count, 2, 0, GLES20.GL_RGBA, GLES20.GL_FLOAT, fb)
        tableKey = key
    }

    private fun tex(): Int {
        val t = IntArray(1).also { GLES20.glGenTextures(1, it, 0) }[0]
        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        return t
    }

    /**
     * Draws the lens over [src] ([sw] × [sh], RGBA) for file time [us], and returns the result. [top]: the texture's first
     * row is the top of the picture. Keeps the frame buffer, viewport and blending it found.
     */
    fun render(src: Int, sw: Int, sh: Int, top: Boolean, run: CinemaRun, us: Long, export: Boolean, view: Int): Int {
        val p = program()
        if (failed) return src
        val s = run.settings
        val i = run.index(us)
        val maps = run.maps(i)
        val fb = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_FRAMEBUFFER_BINDING, it, 0) }[0]
        val vp = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_VIEWPORT, it, 0) }
        val blend = GLES20.glIsEnabled(GLES20.GL_BLEND); val scissor = GLES20.glIsEnabled(GLES20.GL_SCISSOR_TEST)
        val was = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_CURRENT_PROGRAM, it, 0) }[0]
        GLES20.glDisable(GLES20.GL_BLEND); GLES20.glDisable(GLES20.GL_SCISSOR_TEST)

        val sbox = IntArray(4).also { GLES20.glGetIntegerv(GLES20.GL_SCISSOR_BOX, it, 0) }
        val lite = light
        val settled = export || us == lastUs
        lastUs = us
        // Light phones draw the moving preview smaller and settle on at most 48 samples; export always gets the clip's own setting.
        val k = if (settled) 1f else minOf(1f, (if (lite) 720f else 960f) / max(sw, sh))
        val uCount = if (!settled) 24 else (if (export || !lite) s.samples else minOf(s.samples, 48)).coerceIn(24, 96)
        val w = max((sw * k).toInt(), 8); val h = max((sh * k).toInt(), 8)
        if (w != outW || h != outH) {
            if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
            outTex = tex()
            GLES30.glTexStorage2D(GLES20.GL_TEXTURE_2D, 1, GLES30.GL_RGBA16F, w, h)
            outFbo = IntArray(1).also { GLES20.glGenFramebuffers(1, it, 0) }[0]
            GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
            GLES20.glFramebufferTexture2D(GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, outTex, 0)
            outW = w; outH = h
        }
        if (depthTex == 0) { depthTex = tex(); fgTex = tex() }
        if (loaded !== run || loadedIndex != i) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
            GlRenderer.upload(depthTex, maps.depth, false)
            GlRenderer.upload(fgTex, maps.foreground, true)
            loaded = run; loadedIndex = i
        }
        GLES20.glUseProgram(p)
        fun u(n: String) = GLES20.glGetUniformLocation(p, n)
        fun bind(unit: Int, t: Int, n: String) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + unit); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, t); GLES20.glUniform1i(u(n), unit) }
        bind(0, src, "uImage"); bind(1, depthTex, "uDepth"); bind(2, fgTex, "uForeground")
        var tablePrev = -1
        if (useTable) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + TABLE_UNIT)
            tablePrev = IntArray(1).also { GLES20.glGetIntegerv(GLES20.GL_TEXTURE_BINDING_2D, it, 0) }[0]
            table(uCount, s.shape, s.rotation)
            bind(TABLE_UNIT, tableTex, "uTable")
        }
        GLES20.glUniform2f(u("uSize"), w.toFloat(), h.toFloat())
        GLES20.glUniform2f(u("uMapSize"), maps.foreground.width.toFloat(), maps.foreground.height.toFloat())
        GLES20.glUniform1f(u("uFocus"), run.track.focus[i])
        GLES20.glUniform1f(u("uStrength"), s.strength)
        GLES20.glUniform1f(u("uBand"), s.band)
        GLES20.glUniform1f(u("uRotation"), s.rotation)
        GLES20.glUniform1f(u("uHighlight"), s.highlight)
        GLES20.glUniform1f(u("uRim"), s.rim)
        GLES20.glUniform1f(u("uBreathing"), s.breathing)
        GLES20.glUniform1i(u("uShape"), s.shape)
        GLES20.glUniform1i(u("uSamples"), uCount)
        GLES20.glUniform1i(u("uPortrait"), if (s.portrait) 1 else 0)
        GLES20.glUniform1i(u("uShowDepth"), view)
        GLES20.glUniform1i(u("uOriginal"), 0)
        GLES20.glUniform1i(u("uTop"), if (top) 1 else 0)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, outFbo)
        GLES20.glViewport(0, 0, w, h)
        GLES20.glVertexAttribPointer(0, 2, GLES20.GL_FLOAT, false, 0, quad)
        GLES20.glEnableVertexAttribArray(0)
        // A light phone's GPU gets big frames in strips, each handed over on its own: one long draw can run past the
        // driver's time limit and lose the context.
        val bands = if (lite) maxOf(1, Math.ceil(w.toDouble() * h / 500_000.0).toInt()) else 1
        if (bands > 1) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        for (b in 0 until bands) {
            if (bands > 1) { val y0 = h * b / bands; val y1 = h * (b + 1) / bands; GLES20.glScissor(0, y0, w, y1 - y0) }
            GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
            if (bands > 1) GLES20.glFlush()
        }
        if (bands > 1) { GLES20.glDisable(GLES20.GL_SCISSOR_TEST); GLES20.glScissor(sbox[0], sbox[1], sbox[2], sbox[3]) }

        if (tablePrev >= 0) { GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + TABLE_UNIT); GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tablePrev) }
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glUseProgram(was)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fb)
        GLES20.glViewport(vp[0], vp[1], vp[2], vp[3])
        if (blend) GLES20.glEnable(GLES20.GL_BLEND)
        if (scissor) GLES20.glEnable(GLES20.GL_SCISSOR_TEST)
        // A frame that stops moving is drawn again at full quality.
        if (!settled) settle?.invoke()
        return outTex
    }

    /** The depth map drawn with the last frame (a texture; 0: none), for the Lens pass that follows. */
    val depthTexture: Int get() = if (loaded != null && depthTex != 0) depthTex else 0

    /** The same depth map as numbers, or null. */
    fun depthMap(): LensDepth? {
        val r = loaded ?: return null
        return runCatching { val m = r.maps(loadedIndex); LensDepth(m.values, m.width, m.height) }.getOrNull()
    }

    fun release() {
        if (outTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(outTex), 0); GLES20.glDeleteFramebuffers(1, intArrayOf(outFbo), 0) }
        if (depthTex != 0) GLES20.glDeleteTextures(2, intArrayOf(depthTex, fgTex), 0)
        if (tableTex != 0) { GLES20.glDeleteTextures(1, intArrayOf(tableTex), 0); tableTex = 0; tableKey = "" }
        outTex = 0; depthTex = 0; fgTex = 0; outW = 0; outH = 0; loaded = null; loadedIndex = -1
    }

    companion object {
        /** The texture unit the sample table sits on: above every unit the rest of the app uses. */
        private const val TABLE_UNIT = 10
        /** What the preview shows: 0 the picture, 1 the depth map, 2 the zone in focus. */
        @Volatile var view = 0
        /** Asks the preview for a fresh frame (the view changed while paused). */
        @Volatile var redraw: (() -> Unit)? = null
        /** Asks for this frame again soon, so a frame that holds still comes up at full quality. */
        @Volatile var settle: (() -> Unit)? = null
    }
}
