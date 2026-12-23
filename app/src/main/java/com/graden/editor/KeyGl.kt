package com.graden.editor

import android.opengl.GLES20

/**
 * The shader side of Key and Mask (see [KeyFx]). [GLSL] goes into the grade shader just before its main(); the grade's
 * main() calls keyBegin() first, hands the picture through keyColour() and writes keyOut(). The preview and the export
 * both build from that one shader, so they cut a picture out exactly alike.
 *
 * The alpha it writes is premultiplied, which is what the preview's surface and the export's compositor both expect.
 */
object KeyShader {
    /** The matte texture's unit: above every unit the grade already reads. */
    const val MATTE_UNIT = 13

    const val GLSL = """
// ---- key and mask --------------------------------------------------------------------------------
uniform vec4 uK[48];
uniform sampler2D uMatte;
float gKeyA = 1.0;
float gKeyC = 1.0;

float kLuma(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
vec2 kChroma(vec3 c) { float y = kLuma(c); return vec2((c.b - y) * 0.564, (c.r - y) * 0.713); }

/** 1 where the picture is kept, 0 where the screen colour is: distance in chroma over luma, so a shadowed screen still keys. */
float keyFull(vec3 c) {
    float y = kLuma(c);
    vec2 v = kChroma(c) / max(y, 0.08);
    vec2 k = uK[1].xy / max(uK[1].z, 0.08);
    float d = length(v - k);
    float tol = uK[2].x * 1.2;
    float soft = max(uK[2].y * 1.2, 0.01);
    float m = smoothstep(tol, tol + soft, d);
    float ky = uK[1].z;
    m = max(m, uK[2].z * smoothstep(ky + 0.10, ky + 0.40, y));
    m = max(m, uK[2].w * (1.0 - smoothstep(0.02, 0.02 + 0.5 * ky, y)));
    float ped = uK[3].x;
    return clamp((m - ped) / max(1.0 - ped, 0.01), 0.0, 1.0);
}

float keyEval(vec3 c0) {
    float m = keyFull(c0);
    float ch = uK[3].y;
    float so = uK[3].z;
    if (abs(ch) > 0.002 || so > 0.002) {
        vec2 px = uTexel * (1.0 + 5.0 * max(abs(ch), so));
        float mn = m;
        float mx = m;
        float sum = m;
        for (int i = 0; i < 8; i++) {
            float a = float(i) * 0.7853982;
            float s = keyFull(raw(vUv + vec2(cos(a), sin(a)) * px));
            mn = min(mn, s);
            mx = max(mx, s);
            sum += s;
        }
        if (ch > 0.0) m = mix(m, mn, min(ch * 1.5, 1.0));
        else m = mix(m, mx, min(-ch * 1.5, 1.0));
        m = mix(m, sum / 9.0, min(so * 1.5, 1.0));
    }
    return m;
}

float sdEllipse(vec2 p, vec2 r) {
    float k0 = length(p / r);
    float k1 = length(p / (r * r));
    return k1 > 1e-6 ? k0 * (k0 - 1.0) / k1 : -min(r.x, r.y);
}
float sdRoundBox(vec2 p, vec2 b, float r) {
    vec2 q = abs(p) - b + r;
    return min(max(q.x, q.y), 0.0) + length(max(q, 0.0)) - r;
}

/** The manual masks, combined in order: add, subtract or intersect. */
float shapeEval() {
    vec2 ar = vec2(aspect(), 1.0);
    vec2 pa = pic(vUv) * ar;
    float acc = uK[8].z > 0.5 ? 1.0 : 0.0;
    for (int s = 0; s < 3; s++) {
        if (float(s) >= uK[0].y) break;
        vec4 h0 = uK[8 + s * 12];
        vec4 h1 = uK[9 + s * 12];
        vec4 h2 = uK[10 + s * 12];
        float n = uK[11 + s * 12].x;
        float sd = 1e3;
        if (h0.x < 1.5) {
            vec2 q = pa - h1.xy * ar;
            float ca = cos(-h2.x);
            float sa = sin(-h2.x);
            q = vec2(q.x * ca - q.y * sa, q.x * sa + q.y * ca);
            vec2 r = max(h1.zw, vec2(1e-4));
            if (h0.x < 0.5) sd = sdEllipse(q, r);
            else sd = sdRoundBox(q, r, h2.w * min(r.x, r.y));
        } else {
            vec2 v0 = uK[12 + s * 12].xy * ar;
            float d = dot(pa - v0, pa - v0);
            float sg = 1.0;
            for (int i = 0; i < 16; i++) {
                if (float(i) >= n) break;
                vec4 pv = uK[12 + s * 12 + i / 2];
                vec4 nv = uK[12 + s * 12 + (i + 1) / 2];
                vec2 a = (i - (i / 2) * 2 == 0 ? pv.xy : pv.zw) * ar;
                vec2 b = (float(i + 1) >= n) ? v0 : ((i + 1) - ((i + 1) / 2) * 2 == 0 ? nv.xy : nv.zw) * ar;
                vec2 e = b - a;
                vec2 w = pa - a;
                vec2 bq = w - e * clamp(dot(w, e) / max(dot(e, e), 1e-8), 0.0, 1.0);
                d = min(d, dot(bq, bq));
                bool c1 = pa.y >= a.y;
                bool c2 = pa.y < b.y;
                bool c3 = e.x * w.y > e.y * w.x;
                if ((c1 && c2 && c3) || (!c1 && !c2 && !c3)) sg = -sg;
            }
            sd = sg * sqrt(d);
        }
        sd -= h2.z;
        float f = max(h2.y, 1e-4);
        float m = 1.0 - smoothstep(-f, f, sd);
        if (h0.y > 0.5) m = 1.0 - m;
        m *= h0.w;
        if (h0.z < 0.5) acc = acc + m - acc * m;
        else if (h0.z < 1.5) acc = acc * (1.0 - m);
        else acc = acc * m;
    }
    return clamp(acc, 0.0, 1.0);
}

/** The magic matte, sharpened to the picture's own edges, then cleaned, grown or shrunk, blurred, inverted. */
float magicEval() {
    vec2 q = pic(vUv);
    vec2 tx = uK[7].xy;
    float ys = uL[71].y > 0.5 ? -1.0 : 1.0;
    float m = texture2D(uMatte, q).r;
    float rf = uK[5].y;
    if (rf > 0.002) {
        vec3 c0 = raw(vUv);
        float sig = mix(0.35, 0.07, rf);
        float acc = 0.0;
        float ws = 0.0;
        for (int j = -1; j <= 1; j++) {
            for (int i = -1; i <= 1; i++) {
                vec2 o = vec2(float(i), float(j)) * tx * 0.9;
                vec3 dc = raw(vUv + vec2(o.x, o.y * ys)) - c0;
                float w = exp(-dot(dc, dc) / (sig * sig));
                if (i != 0 || j != 0) w *= 0.7;
                acc += texture2D(uMatte, q + o).r * w;
                ws += w;
            }
        }
        m = mix(m, acc / max(ws, 1e-4), rf);
    }
    float gr = uK[6].x;
    float bl = uK[6].y;
    if (abs(gr) > 0.002 || bl > 0.002) {
        float r = abs(gr) * 4.0 + bl * 5.0 + 1.0;
        float mn = m;
        float mx = m;
        float sum = m;
        for (int i = 0; i < 8; i++) {
            float a = float(i) * 0.7853982;
            float s = texture2D(uMatte, q + vec2(cos(a), sin(a)) * tx * r).r;
            mn = min(mn, s);
            mx = max(mx, s);
            sum += s;
        }
        if (gr > 0.0) m = mix(m, mx, min(gr * 2.0, 1.0));
        else if (gr < 0.0) m = mix(m, mn, min(-gr * 2.0, 1.0));
        m = mix(m, sum / 9.0, min(bl * 2.0, 1.0));
    }
    m = clamp((m - uK[5].z) / max(uK[5].w - uK[5].z, 0.01), 0.0, 1.0);
    if (uK[5].x > 0.5) m = 1.0 - m;
    return mix(1.0, m, uK[6].z);
}

/** Works out this pixel's alpha from the screen key, the shapes and the magic matte. */
void keyBegin() {
    gKeyA = 1.0;
    gKeyC = 1.0;
    if (uK[0].x < 0.5 && uK[0].y < 0.5 && uK[0].w < 0.5) return;
    float a = 1.0;
    if (uK[0].x > 0.5) { gKeyC = keyEval(raw(vUv)); a *= gKeyC; }
    if (uK[0].y > 0.5) a *= shapeEval();
    if (uK[0].w > 0.5) a *= magicEval();
    gKeyA = a;
}

/** Takes the screen's colour out of what the screen key leaves: edge pixels worked out again without it, spill removed. */
vec3 keyColour(vec3 c) {
    if (uK[0].x < 0.5) return c;
    float a = gKeyC;
    vec3 kc = uK[4].rgb;
    if (uK[3].w > 0.001 && a < 0.999) {
        vec3 fg = clamp((c - (1.0 - a) * kc) / max(a, 0.15), 0.0, 1.0);
        c = mix(c, fg, uK[3].w * (1.0 - a) * step(0.01, a));
    }
    float ds = uK[1].w;
    if (ds > 0.001) {
        float y = kLuma(c);
        vec2 v = kChroma(c);
        vec2 k = uK[1].xy;
        float kl = length(k);
        if (kl > 1e-4) {
            vec2 kd = k / kl;
            float comp = dot(v, kd);
            float vl = length(v);
            if (comp > 0.0 && vl > 1e-5) {
                float t = mix(0.9, 0.15, uK[4].w);
                float w = smoothstep(t, min(t + 0.3, 0.999), comp / vl);
                v -= kd * comp * ds * w;
                float r = y + v.y / 0.713;
                float b = y + v.x / 0.564;
                float g = (y - 0.299 * r - 0.114 * b) / 0.587;
                c = vec3(r, g, b);
            }
        }
    }
    return c;
}

/** The finished pixel: premultiplied, or the matte alone, or over a chequerboard to see the see-through parts. */
vec4 keyOut(vec3 o) {
    float a = gKeyA;
    float vw = uK[0].z;
    if (vw > 0.5 && vw < 1.5) return vec4(vec3(a), 1.0);
    if (vw > 2.5) return vec4(mix(o, vec3(0.95, 0.12, 0.2), (1.0 - a) * 0.65), 1.0);
    if (vw > 1.5) {
        vec2 g = floor(gl_FragCoord.xy / 14.0);
        vec3 bg = mix(vec3(0.20), vec3(0.34), mod(g.x + g.y, 2.0));
        return vec4(mix(bg, o, a), 1.0);
    }
    return vec4(o * a, a);
}
"""
}

/**
 * Hands one picture's key block and its matte to the shader programs, the way [StabGl] hands over stabilisation:
 * [set] on the program in use, just before drawing. Uniform places are kept per program.
 */
class KeyGl {
    private val block = FloatArray(KeyFx.SIZE * 4)
    private val places = HashMap<Int, IntArray>()
    private val none = FloatArray(KeyFx.SIZE * 4)

    /**
     * Sets the key for the next draw. [fx] null or inactive turns it off; [us] is the source time, [aspect] the picture's
     * width over its height; [matte] the magic matte's texture for this moment, if there is one.
     */
    fun set(prog: Int, fx: KeyFx?, us: Long, aspect: Float, matte: MatteFrame?) {
        val at = places.getOrPut(prog) { intArrayOf(GLES20.glGetUniformLocation(prog, "uK"), GLES20.glGetUniformLocation(prog, "uMatte")) }
        if (at[0] < 0) return
        val on = fx != null && fx.active
        if (on) fx!!.pack(us, aspect, block, matte?.width ?: 0, matte?.height ?: 0)
        GLES20.glUniform4fv(at[0], KeyFx.SIZE, if (on) block else none, 0)
        if (at[1] >= 0) {
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + KeyShader.MATTE_UNIT)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, matte?.texture ?: 0)
            GLES20.glUniform1i(at[1], KeyShader.MATTE_UNIT)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        }
    }

    fun forget(prog: Int) { places.remove(prog) }

    private var tex = 0
    private var texW = 0
    private var texH = 0
    private var shownId = ""
    private var shownFrame = -1
    private var scratch: java.nio.ByteBuffer? = null

    /** The magic matte [id] at source time [us] as a texture on this GL context, or null when it isn't there. GL thread only. */
    fun matte(id: String, us: Long): MatteFrame? {
        if (id.isEmpty()) return null
        val r = MatteStore.reader(id) ?: return null
        val i = r.nearest(us)
        if (i < 0) return null
        if (tex == 0) {
            val t = IntArray(1)
            GLES20.glGenTextures(1, t, 0)
            tex = t[0]
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_LINEAR)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_S, GLES20.GL_CLAMP_TO_EDGE)
            GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_WRAP_T, GLES20.GL_CLAMP_TO_EDGE)
        }
        if (id != shownId || i != shownFrame || r.width != texW || r.height != texH) {
            val bytes = r.frame(i)
            var b = scratch
            if (b == null || b.capacity() < bytes.size) { b = java.nio.ByteBuffer.allocateDirect(bytes.size); scratch = b }
            b!!.clear(); b.put(bytes); b.position(0)
            val keep = IntArray(1)
            GLES20.glGetIntegerv(GLES20.GL_ACTIVE_TEXTURE, keep, 0)
            GLES20.glActiveTexture(GLES20.GL_TEXTURE0 + KeyShader.MATTE_UNIT)
            GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, tex)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 1)
            android.opengl.GLES30.glTexImage2D(GLES20.GL_TEXTURE_2D, 0, android.opengl.GLES30.GL_R8, r.width, r.height, 0,
                android.opengl.GLES30.GL_RED, GLES20.GL_UNSIGNED_BYTE, b)
            GLES20.glPixelStorei(GLES20.GL_UNPACK_ALIGNMENT, 4)
            GLES20.glActiveTexture(keep[0])
            shownId = id; shownFrame = i; texW = r.width; texH = r.height
        }
        return MatteFrame(tex, texW, texH)
    }
}

/** A matte frame on the GPU: the texture to read and its size in texels. */
class MatteFrame(val texture: Int, val width: Int, val height: Int)
