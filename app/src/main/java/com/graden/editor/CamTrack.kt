package com.graden.editor

import android.content.Context
import android.graphics.Bitmap
import android.media.Image
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicBoolean

/** The camera tracker's native half (camtrack_jni.cpp, in the visual gyro's library). */
object CamTrackNative {
    val available: Boolean get() = VGyroNative.available

    @JvmStatic external fun create(w: Int, h: Int, maxPts: Int): Long
    @JvmStatic external fun release(handle: Long)
    @JvmStatic external fun feed(handle: Long, gray: ByteBuffer, stat: FloatArray): Int
    @JvmStatic external fun points(handle: Long, frame: Int, out: FloatArray, maxN: Int): Int
    @JvmStatic external fun live(handle: Long, out: FloatArray, maxN: Int): Int
    @JvmStatic external fun trackInfo(handle: Long, id: Int, stats: FloatArray, path: FloatArray): Int
    @JvmStatic external fun reject(handle: Long, id: Int)
    @JvmStatic external fun solve(handle: Long, hfov: Float, out: FloatArray, info: FloatArray): Int
}

/** What a tracked point is doing; the screen colours follow it. */
object TrackState {
    const val NEW = 0
    const val TRACKED = 1
    const val ACCEPTED = 2
    const val REJECTED = 3
}

/** How the camera moved between a frame and the one before it. */
object PairModel {
    const val FAILED = 0
    const val ROTATION = 1
    const val PLANAR = 2
    const val GENERAL = 3
    const val STILL = 4
    const val REFERENCE = 5

    fun label(m: Int) = when (m) {
        ROTATION -> "turned in place"
        PLANAR -> "flat scene"
        GENERAL -> "moved through depth"
        STILL -> "did not move"
        REFERENCE -> "first frame"
        else -> "no solution"
    }
}

/** Limits that decide what the tracker calls a good or a poor solve. Change them to suit the footage. */
object TrackRules {
    var successSolved = 0.8f
    var successInlierRatio = 0.6f
    var successError = 1.5f
    var partialSolved = 0.4f
    var lowCoverage = 0.35f
    var movingShare = 0.25f
    var stillShare = 0.5f
    var blurSharpness = 15f

    /** Epipolar error, in pixels of the analysis picture, below which a frame is drawn green / yellow. */
    var errGood = 1.0f
    var errOk = 2.0f
}

class TrackPoint(val id: Int, val x: Float, val y: Float, val state: Int, val age: Int)

class TrackInfo(val first: Int, val length: Int, val state: Int, val inliers: Int, val outliers: Int, val epipolarOutliers: Int, val path: FloatArray)

/** The camera solve: for every analysed frame how the camera moved, and how well that explains the tracked points. */
class CamSolve(val frames: Int, private val data: FloatArray, private val info: FloatArray) {
    private fun at(f: Int, k: Int) = data[f * RES + k]

    /** The camera's turn since the first frame, as a quaternion (w, x, y, z). */
    fun quat(f: Int) = floatArrayOf(at(f, 0), at(f, 1), at(f, 2), at(f, 3))

    /** The direction the camera moved since the frame before (unit, first-frame axes), when moving through depth was found. */
    fun moveDir(f: Int) = floatArrayOf(at(f, 4), at(f, 5), at(f, 6))
    fun model(f: Int) = at(f, 7).toInt()
    fun inliers(f: Int) = at(f, 8).toInt()
    fun matches(f: Int) = at(f, 9).toInt()
    fun ratio(f: Int) = at(f, 10)

    /** Epipolar error of frame [f] against the one before: pixels the matched points sit off the camera-motion model. */
    fun error(f: Int) = at(f, 11)
    fun parallax(f: Int) = at(f, 12)
    fun sharpness(f: Int) = at(f, 13)

    val validPairs get() = info[1].toInt()
    val general get() = info[2].toInt()
    val planar get() = info[3].toInt()
    val rotation get() = info[4].toInt()
    val failed get() = info[5].toInt()
    val still get() = info[6].toInt()
    val meanRatio get() = info[7]
    val medianError get() = info[8]
    val tracksTotal get() = info[9].toInt()
    val tracksRejected get() = info[10].toInt()
    val tracksAccepted get() = info[11].toInt()
    val hfov get() = info[12]
    val lensFound get() = info[13] > 0f
    val meanSharpness get() = info[14]
    val meanCoverage get() = info[15]

    private val pairs get() = (frames - 1).coerceAtLeast(1)
    val solvedShare get() = validPairs.toFloat() / pairs
    val rejectedShare get() = if (tracksTotal == 0) 0f else tracksRejected.toFloat() / tracksTotal

    val sceneClass: String
        get() {
            val v = validPairs.coerceAtLeast(1)
            return when {
                frames < 10 || validPairs < 5 -> "Not enough data"
                still.toFloat() / v >= TrackRules.stillShare -> "Camera mostly still"
                general.toFloat() / v >= 0.4f -> "Typical: the camera moves through the scene"
                rotation.toFloat() / v >= 0.5f -> "Tripod pan: turns without moving sideways"
                (planar + rotation).toFloat() / v >= 0.5f -> "Mostly flat scene"
                else -> "Uncertain"
            }
        }

    /** 0 failed, 1 partial, 2 solved. */
    val status: Int
        get() = when {
            sceneClass == "Not enough data" -> 0
            solvedShare >= TrackRules.successSolved && meanRatio >= TrackRules.successInlierRatio && medianError <= TrackRules.successError -> 2
            solvedShare >= TrackRules.partialSolved -> 1
            else -> 0
        }

    /** What the numbers say about the footage, in words. */
    val notes: List<String>
        get() {
            val n = ArrayList<String>()
            val v = validPairs.coerceAtLeast(1)
            if (frames < 10) n += "Only $frames frames were analysed: too few to solve a camera."
            if (still.toFloat() / v >= TrackRules.stillShare) n += "The picture hardly moves between frames, so there is no camera movement to recover."
            if (meanCoverage < TrackRules.lowCoverage) n += "Points cover only ${(meanCoverage * 100).toInt()}% of the picture: little texture to track."
            if (rejectedShare >= TrackRules.movingShare) n += "${(rejectedShare * 100).toInt()}% of the points do not move like the still scene (people, vehicles, or poor tracking)."
            if (meanSharpness < TrackRules.blurSharpness) n += "The picture is soft or motion-blurred, which makes tracking less reliable."
            if (failed > pairs / 2) n += "More than half of the frame pairs found no camera solution."
            if (general == 0 && (planar + rotation) > 0 && still.toFloat() / v < TrackRules.stillShare) n += "No frame pair showed depth parallax: a camera that only turns, or a flat scene, cannot give a 3D position."
            if (!lensFound) n += "The lens could not be told from the footage, so ${hfov.toInt()}° field of view is assumed. Set it if you know it."
            return n
        }

    companion object {
        const val RES = 14
        const val INFO = 16
    }
}

/**
 * One tracking run over one clip: the native tracker, the thumbnails to show points over, and the way back from a
 * frame number to the source time.
 */
class CamTracker private constructor(val w: Int, val h: Int, maxPts: Int, private val thumbStep: Int) {
    private val handle: Long = CamTrackNative.create(w, h, maxPts)
    private var released = false

    @Volatile var frames = 0
        private set
    val timesUs = ArrayList<Long>()
    private val thumbs = ArrayList<Bitmap>()
    private val thumbFrames = ArrayList<Int>()
    private val liveBmp: Bitmap = Bitmap.createBitmap(w / 2, h / 2, Bitmap.Config.RGB_565)
    private val buf = FloatArray(MAX_SHOWN * 5)

    @Volatile var active = 0
        private set

    /** The newest frame's picture while tracking runs. */
    fun liveBitmap(): Bitmap = liveBmp

    /** The nearest stored picture at or before [frame] (every few frames one is kept). */
    fun thumbFor(frame: Int): Bitmap? {
        var best: Bitmap? = null
        for (i in thumbFrames.indices) { if (thumbFrames[i] <= frame) best = thumbs[i] else break }
        return best ?: thumbs.firstOrNull()
    }

    private fun toPoints(n: Int): List<TrackPoint> {
        val l = ArrayList<TrackPoint>(n)
        for (i in 0 until n) l += TrackPoint(buf[i * 5].toInt(), buf[i * 5 + 1], buf[i * 5 + 2], buf[i * 5 + 3].toInt(), buf[i * 5 + 4].toInt())
        return l
    }

    /** The points of the newest frame; safe to ask for while tracking runs. */
    fun livePoints(): List<TrackPoint> = if (released) emptyList() else toPoints(CamTrackNative.live(handle, buf, MAX_SHOWN))

    /** The points of [frame]; not to be asked for while tracking or solving runs. */
    fun pointsAt(frame: Int): List<TrackPoint> = if (released) emptyList() else toPoints(CamTrackNative.points(handle, frame, buf, MAX_SHOWN))

    fun info(id: Int): TrackInfo? {
        if (released) return null
        val s = FloatArray(6)
        val path = FloatArray(MAX_PATH * 2)
        val n = CamTrackNative.trackInfo(handle, id, s, path)
        if (n <= 0) return null
        return TrackInfo(s[0].toInt(), s[1].toInt(), s[2].toInt(), s[3].toInt(), s[4].toInt(), s[5].toInt(), path.copyOf(n * 2))
    }

    fun reject(id: Int) { if (!released) CamTrackNative.reject(handle, id) }

    /** Solves the camera from the tracks; [hfov] 0 tries several lenses. */
    fun solve(hfov: Float): CamSolve? {
        if (released || frames < 2) return null
        val out = FloatArray(frames * CamSolve.RES)
        val info = FloatArray(CamSolve.INFO)
        val n = CamTrackNative.solve(handle, hfov, out, info)
        return if (n < 2) null else CamSolve(n, out, info)
    }

    fun release() {
        if (released) return
        released = true
        CamTrackNative.release(handle)
    }

    private fun picture(gray: ByteArray, bmp: Bitmap) {
        val tw = w / 2; val th = h / 2
        val px = IntArray(tw * th)
        var o = 0
        for (y in 0 until th) for (x in 0 until tw) {
            val i = (y * 2) * w + x * 2
            val g = ((gray[i].toInt() and 0xFF) + (gray[i + 1].toInt() and 0xFF) + (gray[i + w].toInt() and 0xFF) + (gray[i + w + 1].toInt() and 0xFF)) shr 2
            px[o++] = (0xFF shl 24) or (g shl 16) or (g shl 8) or g
        }
        bmp.setPixels(px, 0, tw, 0, 0, tw, th)
    }

    companion object {
        const val MAX_SHOWN = 4000
        const val MAX_PATH = 3000

        /**
         * Decodes the clip's part [inUs]..[outUs] frame by frame (a bounded number of them, [targetFps] a second at most),
         * shrinks each to [longEdge] pixels, and tracks points through them. Nothing but the newest frames' small
         * pictures is kept. [onFrame] is told about every frame; [cancel] stops it, keeping what was tracked.
         */
        fun analyse(
            ctx: Context, uri: Uri, inUs: Long, outUs: Long, longEdge: Int, maxPts: Int, targetFps: Float, maxFrames: Int,
            cancel: AtomicBoolean, onTracker: (CamTracker) -> Unit, onFrame: (CamTracker, Int, Long) -> Unit,
        ): CamTracker {
            val ex = MediaExtractor()
            var codec: MediaCodec? = null
            try {
                ex.setDataSource(ctx, uri, null)
                var track = -1
                var format: MediaFormat? = null
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    if ((f.getString(MediaFormat.KEY_MIME) ?: "").startsWith("video/")) { track = i; format = f; break }
                }
                if (track < 0 || format == null) throw IllegalStateException("This clip has no video to track.")
                ex.selectTrack(track)
                val sw = format.getInteger(MediaFormat.KEY_WIDTH)
                val sh = format.getInteger(MediaFormat.KEY_HEIGHT)
                val rot = if (format.containsKey(MediaFormat.KEY_ROTATION)) format.getInteger(MediaFormat.KEY_ROTATION) else 0
                val uw = if (rot % 180 == 0) sw else sh
                val uh = if (rot % 180 == 0) sh else sw
                val scale = longEdge.toFloat() / maxOf(uw, uh)
                val dw = ((uw * scale).toInt() and 1.inv()).coerceAtLeast(64)
                val dh = ((uh * scale).toInt() and 1.inv()).coerceAtLeast(64)
                val interval = (1_000_000f / targetFps).toLong().coerceAtLeast(1L)
                val est = ((outUs - inUs) / interval).toInt().coerceIn(1, maxFrames)
                val t = CamTracker(dw, dh, maxPts, maxOf(1, est / 80))
                onTracker(t)
                val c = MediaCodec.createDecoderByType(format.getString(MediaFormat.KEY_MIME)!!)
                codec = c
                c.configure(format, null, null, 0)
                c.start()
                ex.seekTo(inUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                val bi = MediaCodec.BufferInfo()
                val gray = ByteArray(dw * dh)
                val direct = ByteBuffer.allocateDirect(dw * dh)
                val stat = FloatArray(6)
                var inDone = false
                var outDone = false
                var due = inUs
                var idle = 0
                while (!outDone && !cancel.get()) {
                    var moved = false
                    if (!inDone) {
                        val ib = c.dequeueInputBuffer(5_000)
                        if (ib >= 0) {
                            val ibuf = c.getInputBuffer(ib)!!
                            val n = ex.readSampleData(ibuf, 0)
                            if (n < 0) { c.queueInputBuffer(ib, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                            else { c.queueInputBuffer(ib, 0, n, ex.sampleTime, 0); ex.advance() }
                            moved = true
                        }
                    }
                    val ob = c.dequeueOutputBuffer(bi, 5_000)
                    if (ob >= 0) {
                        moved = true
                        val pts = bi.presentationTimeUs
                        if (bi.size > 0 && pts >= inUs && pts < outUs && pts + interval / 4 >= due) {
                            val img = c.getOutputImage(ob)
                            if (img != null) {
                                toGray(img, rot, dw, dh, gray)
                                img.close()
                                direct.clear(); direct.put(gray); direct.rewind()
                                val f = CamTrackNative.feed(t.handle, direct, stat)
                                if (f < 0) throw IllegalStateException("Tracking failed inside frame ${t.frames} (code $f).")
                                t.timesUs.add(pts)
                                t.frames = f + 1
                                t.active = stat[0].toInt()
                                if (f % t.thumbStep == 0) {
                                    val tb = Bitmap.createBitmap(dw / 2, dh / 2, Bitmap.Config.RGB_565)
                                    t.picture(gray, tb)
                                    t.thumbs.add(tb); t.thumbFrames.add(f)
                                }
                                if (f % 2 == 0) t.picture(gray, t.liveBmp)
                                due = pts + interval
                                onFrame(t, f, pts)
                            }
                        }
                        c.releaseOutputBuffer(ob, false)
                        if ((bi.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0 || pts >= outUs || t.frames >= maxFrames) outDone = true
                    }
                    if (!moved && ++idle > 400) throw IllegalStateException("The decoder stopped delivering frames.")
                    if (moved) idle = 0
                }
                return t
            } finally {
                runCatching { codec?.stop() }
                runCatching { codec?.release() }
                runCatching { ex.release() }
            }
        }

        /** The picture's brightness at [dw]×[dh], upright, each pixel the average of four samples. */
        private fun toGray(img: Image, rot: Int, dw: Int, dh: Int, out: ByteArray) {
            val p = img.planes[0]
            val buf = p.buffer
            val rs = p.rowStride
            val ps = p.pixelStride
            val sw = img.width
            val sh = img.height
            val uw = if (rot % 180 == 0) sw else sh
            val uh = if (rot % 180 == 0) sh else sw
            val kx = uw.toFloat() / dw
            val ky = uh.toFloat() / dh
            var o = 0
            for (y in 0 until dh) {
                for (x in 0 until dw) {
                    var sum = 0
                    for (q in 0..3) {
                        val ux = ((x + 0.25f + 0.5f * (q and 1)) * kx).toInt().coerceIn(0, uw - 1)
                        val uy = ((y + 0.25f + 0.5f * (q shr 1)) * ky).toInt().coerceIn(0, uh - 1)
                        val sx: Int
                        val sy: Int
                        when (rot) {
                            90 -> { sx = uy; sy = sh - 1 - ux }
                            180 -> { sx = sw - 1 - ux; sy = sh - 1 - uy }
                            270 -> { sx = sw - 1 - uy; sy = ux }
                            else -> { sx = ux; sy = uy }
                        }
                        sum += buf.get(sy * rs + sx * ps).toInt() and 0xFF
                    }
                    out[o++] = (sum shr 2).toByte()
                }
            }
        }
    }
}
