package com.graden.editor

import android.content.Context
import com.graden.editor.cinema.FocusEdits
import kotlin.concurrent.thread

/** What the scan knows about one frame: the depth map, and the tracked subject's place and depth. */
class LensFrame(val depth: LensDepth, val x: Float, val y: Float, val d: Float)

/**
 * The lenses' view into Cinema's analysis of a clip (depth map and AI subject tracking), read without switching Cinema
 * DOF on. The clip must have been scanned once; tracking is resolved once per file and picked subject, then reused.
 */
object LensScan {
    private val runs = HashMap<String, CinemaRun>()
    private val building = HashSet<String>()

    /** True when [uri] has been scanned. */
    fun scanned(context: Context, uri: String): Boolean = runCatching { CinemaRun.cache(context, uri).ready() }.getOrDefault(false)

    /**
     * The scan of the frame at source time [us], or null (not scanned, or still loading). With [wait] false (preview) the
     * tracking is prepared in the background and [ready] is called when done.
     */
    fun frame(context: Context, uri: String?, lens: Lens, us: Long, wait: Boolean, ready: () -> Unit): LensFrame? {
        if (uri == null) return null
        // A subject picked on one of the lenses (Focus X/Y away from the middle); otherwise the AI chooses.
        val pick = lens.fx.firstOrNull { it.on && it.param("focusMode").base.toInt() == FOCUS_SUBJECT && (it.param("fx").base != 0.5f || it.param("fy").base != 0.5f) }
        val px = pick?.param("fx")?.base; val py = pick?.param("fy")?.base
        val at = pick?.let { (it.param("pickAt").base * 1e6).toLong() } ?: 0L
        val key = "$uri|$px|$py|$at"
        var run = synchronized(this) { runs[key] }
        if (run == null) {
            val app = context.applicationContext
            val build = {
                runCatching {
                    if (scanned(app, uri)) {
                        var cinema = Cinema(on = false)
                        if (px != null && py != null) {
                            val plain = CinemaRun.build(app, uri, cinema)
                            if (plain != null) {
                                val i = plain.index(at)
                                val depth = plain.maps(i).at(px, py)
                                cinema = cinema.copy(keys = listOf(CinemaKey(plain.cache.times[i], FocusEdits.TRACK, px, py, depth, 0f, true)))
                            }
                        }
                        CinemaRun.build(app, uri, cinema)?.let { synchronized(this) { if (runs.size > 4) runs.clear(); runs[key] = it } }
                    }
                }.onFailure { android.util.Log.w("LensScan", "scan not read", it) }
                Unit
            }
            if (wait) { build(); run = synchronized(this) { runs[key] } }
            else {
                if (scanned(app, uri) && synchronized(this) { building.add(key) }) thread {
                    build()
                    synchronized(this) { building.remove(key) }
                    ready()
                }
                return null
            }
        }
        val r = run ?: return null
        return runCatching {
            val i = r.index(us)
            val m = r.maps(i)
            // The subject is averaged over a fifth of a second either side, which takes the jitter out; samples that jump
            // (a cut, or another subject) are left out.
            val t = r.cache.times
            var x = 0f; var y = 0f; var d = 0f; var n = 0f
            for (j in maxOf(0, i - 6)..minOf(r.track.x.size - 1, i + 6)) {
                val w = 1f - kotlin.math.abs(t[j] - us) / 200_000f
                if (w <= 0f || kotlin.math.abs(r.track.x[j] - r.track.x[i]) > 0.15f || kotlin.math.abs(r.track.focus[j] - r.track.focus[i]) > 0.2f) continue
                x += r.track.x[j] * w; y += r.track.y[j] * w; d += r.track.focus[j] * w; n += w
            }
            if (n <= 0f) { x = r.track.x[i]; y = r.track.y[i]; d = r.track.focus[i]; n = 1f }
            LensFrame(LensDepth(m.values, m.width, m.height), x / n, y / n, d / n)
        }.getOrNull()
    }

    /** Forget loaded scans (after a clip has been scanned again). */
    fun clear() = synchronized(this) { runs.clear() }

    const val FOCUS_MANUAL = 0; const val FOCUS_NEAR = 1; const val FOCUS_FAR = 2; const val FOCUS_SUBJECT = 3; const val FOCUS_OFF = 4; const val FOCUS_RACK = 5
}
