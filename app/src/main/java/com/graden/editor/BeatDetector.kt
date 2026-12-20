package com.graden.editor

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Finds the beats of a sound by itself.
 *
 *  1. The sound of the clip's stretch is decoded to one channel at about 11 kHz.
 *  2. Onset strength: how much the sound's spectrum grows from one short moment to the next (spectral flux, on a
 *     log scale), which peaks where a drum, a pluck or a word starts.
 *  3. Tempo: the spacing at which those peaks repeat (autocorrelation), leaning towards ordinary tempi.
 *  4. Beats: a path through the peaks that keeps close to that spacing (dynamic programming), so a quiet beat
 *     between two loud ones is still found, and the beats follow a tempo that drifts a little.
 *
 * Beat times are source times of the file, the way a clip keeps its beats.
 */
object BeatDetector {
    class Result(val beatsUs: List<Long>, val bpm: Float)

    private const val WIN = 512
    private const val HOP = 128
    private const val TARGET_RATE = 11025.0
    private const val MAX_SECONDS = 15 * 60

    /** Bands from about 43 Hz to 4.3 kHz, each a fifth wider than the one below (a bin is 21.5 Hz at 11 kHz). */
    private val EDGES: IntArray = run {
        val e = ArrayList<Int>()
        var k = 0
        while (true) {
            val b = (2 * 1.21.pow(k)).roundToInt()
            if (b >= 200) break
            if (e.isEmpty() || b > e.last()) e.add(b)
            k++
        }
        e.add(200)
        e.toIntArray()
    }

    /** The beats in [fromUs] until [toUs] of the file's sound, or null if there is no steady beat to find. */
    fun detect(context: Context, uri: Uri, fromUs: Long, toUs: Long, cancelled: () -> Boolean): Result? {
        val mono = decode(context, uri, fromUs, toUs, cancelled) ?: return null
        if (cancelled()) return null
        val env = onsetStrength(mono.samples, mono.count, cancelled) ?: return null
        val hopSec = HOP / mono.rate
        val period = tempo(env, hopSec) ?: return null
        val frames = track(env, period, cancelled)
        if (frames.size < 4) return null
        val gaps = (1 until frames.size).map { frames[it] - frames[it - 1] }.sorted()
        val bpm = (60.0 / (gaps[gaps.size / 2] * hopSec) * 10).roundToInt() / 10f
        // The onset strength tells roughly where (the peak of a drum lies about 330 samples into its step); the sound
        // itself then tells exactly where: the steepest rise of its loudness close by.
        val beats = frames.map { f -> mono.startUs + (snap(mono.samples, mono.count, mono.rate, f * HOP + 330) / mono.rate * 1_000_000.0).toLong() }
            .filter { it in fromUs until toUs }
        if (beats.size < 4) return null
        return Result(beats, bpm)
    }

    // ---- decoding -----------------------------------------------------------------------------------------------

    private class Mono(val samples: FloatArray, val count: Int, val rate: Double, val startUs: Long)

    private fun decode(context: Context, uri: Uri, fromUs: Long, toUs: Long, cancelled: () -> Boolean): Mono? {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(context, uri, null)
            var format: MediaFormat? = null
            for (i in 0 until ex.trackCount) {
                val f = ex.getTrackFormat(i)
                if (f.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    ex.selectTrack(i)
                    format = f
                    break
                }
            }
            val f = format ?: return null
            val mime = f.getString(MediaFormat.KEY_MIME) ?: return null
            val shift = AudioCodecs.prepare(f)
            val dec = AudioCodecs.decoder(mime)
            codec = dec
            dec.configure(f, null, null, 0)
            dec.start()
            AudioCodecs.seek(ex, mime, fromUs + shift)
            var rate = f.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = max(1, f.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
            var floatPcm = false
            var factor = max(1, (rate / TARGET_RATE).roundToInt())
            var out = FloatArray(1 shl 20)
            var count = 0
            val cap = MAX_SECONDS * 12_000
            var startUs = fromUs
            var started = false
            var skip = 0L
            var acc = 0f
            var accN = 0
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var done = false
            var idle = 0
            while (!done && idle < 500) {
                if (cancelled()) return null
                if (!inputDone) {
                    val i = dec.dequeueInputBuffer(5000)
                    if (i >= 0) {
                        val n = ex.readSampleData(dec.getInputBuffer(i)!!, 0)
                        if (n < 0 || ex.sampleTime > toUs + shift + 200_000L) {
                            dec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            dec.queueInputBuffer(i, 0, n, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                val o = dec.dequeueOutputBuffer(info, 5000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = dec.outputFormat
                    rate = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = max(1, of.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
                    floatPcm = of.containsKey(MediaFormat.KEY_PCM_ENCODING) && of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    factor = max(1, (rate / TARGET_RATE).roundToInt())
                } else if (o >= 0) {
                    idle = 0
                    if (!started) {
                        started = true
                        // The decoder starts a little before the wanted time: those frames are dropped.
                        val bufUs = info.presentationTimeUs - shift
                        if (bufUs < fromUs) skip = (fromUs - bufUs) * rate / 1_000_000L else startUs = bufUs
                    }
                    val buf = dec.getOutputBuffer(o)!!.order(ByteOrder.nativeOrder())
                    val frames = info.size / (if (floatPcm) 4 else 2) / ch
                    val shorts = if (floatPcm) null else buf.asShortBuffer()
                    val floats = if (floatPcm) buf.asFloatBuffer() else null
                    var k = 0
                    for (n in 0 until frames) {
                        var v = 0f
                        for (c in 0 until ch) {
                            v += if (floatPcm) floats!!.get(k++) else shorts!!.get(k++) / 32768f
                        }
                        if (skip > 0) { skip--; continue }
                        acc += v / ch
                        if (++accN >= factor) {
                            if (count == out.size) out = out.copyOf(out.size * 2)
                            out[count++] = acc / accN
                            acc = 0f
                            accN = 0
                        }
                    }
                    dec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) done = true
                    if (count >= cap || startUs + count * 1_000_000L * factor / rate >= toUs) done = true
                } else idle++
            }
            if (count < WIN * 8) return null
            return Mono(out, count, rate.toDouble() / factor, startUs)
        } catch (e: Exception) {
            return null
        } finally {
            runCatching { codec?.stop() }
            runCatching { codec?.release() }
            ex.release()
        }
    }

    // ---- onset strength -----------------------------------------------------------------------------------------

    private class Fft(val n: Int) {
        private val cosT = FloatArray(n / 2) { cos(2 * PI * it / n).toFloat() }
        private val sinT = FloatArray(n / 2) { -sin(2 * PI * it / n).toFloat() }
        private val rev = IntArray(n).also { r ->
            val bits = Integer.numberOfTrailingZeros(n)
            for (i in 0 until n) r[i] = Integer.reverse(i) ushr (32 - bits)
        }

        fun run(re: FloatArray, im: FloatArray) {
            for (i in 0 until n) {
                val j = rev[i]
                if (j > i) {
                    val a = re[i]; re[i] = re[j]; re[j] = a
                    val b = im[i]; im[i] = im[j]; im[j] = b
                }
            }
            var size = 2
            while (size <= n) {
                val half = size / 2
                val step = n / size
                var i = 0
                while (i < n) {
                    var k = 0
                    for (j in i until i + half) {
                        val wr = cosT[k]
                        val wi = sinT[k]
                        val tr = re[j + half] * wr - im[j + half] * wi
                        val ti = re[j + half] * wi + im[j + half] * wr
                        re[j + half] = re[j] - tr
                        im[j + half] = im[j] - ti
                        re[j] += tr
                        im[j] += ti
                        k += step
                    }
                    i += size
                }
                size *= 2
            }
        }
    }

    /** How strongly something starts at each step of [HOP] samples; about 1 on average, 0 where nothing happens. */
    private fun onsetStrength(x: FloatArray, n: Int, cancelled: () -> Boolean): FloatArray? {
        val frames = (n - WIN) / HOP + 1
        if (frames < 64) return null
        val fft = Fft(WIN)
        val window = FloatArray(WIN) { (0.5 - 0.5 * cos(2 * PI * it / WIN)).toFloat() }
        val re = FloatArray(WIN)
        val im = FloatArray(WIN)
        val bands = EDGES.size - 1
        val prev = FloatArray(bands)
        val flux = FloatArray(frames)
        for (f in 0 until frames) {
            if (f and 255 == 0 && cancelled()) return null
            val at = f * HOP
            for (i in 0 until WIN) { re[i] = x[at + i] * window[i]; im[i] = 0f }
            fft.run(re, im)
            var s = 0f
            // Every band counts the same, so a kick (a few low bands) is heard as much as a hi-hat (many high ones).
            for (b in 0 until bands) {
                var m = 0f
                for (k in EDGES[b] until EDGES[b + 1]) m += sqrt(re[k] * re[k] + im[k] * im[k])
                val v = ln(1f + 100f * m / (EDGES[b + 1] - EDGES[b]))
                val d = v - prev[b]
                if (d > 0f) s += d
                prev[b] = v
            }
            flux[f] = if (f == 0) 0f else s
        }
        // What stands out from its surroundings (half a second either side), in units of how much that varies.
        val pre = DoubleArray(frames + 1)
        for (i in 0 until frames) pre[i + 1] = pre[i] + flux[i]
        val r = 21
        val env = FloatArray(frames)
        var sum = 0.0
        var sq = 0.0
        for (i in 0 until frames) {
            val a = max(0, i - r)
            val b = min(frames, i + r + 1)
            val local = (pre[b] - pre[a]) / (b - a)
            val v = max(0.0, flux[i] - local).toFloat()
            env[i] = v
            sum += v
            sq += v.toDouble() * v
        }
        val mean = sum / frames
        val sd = sqrt(max(0.0, sq / frames - mean * mean))
        if (sd < 1e-6) return null   // silence, or a sound that never changes
        for (i in 0 until frames) env[i] = (env[i] / sd).toFloat()
        return env
    }

    // ---- tempo --------------------------------------------------------------------------------------------------

    /** The spacing of the beats, in steps of the onset strength (not a whole number); null if nothing repeats. */
    private fun tempo(env: FloatArray, hopSec: Double): Double? {
        val n = env.size
        val minLag = max(8, (60.0 / 200.0 / hopSec).roundToInt())
        val maxLag = min(n / 2, (60.0 / 50.0 / hopSec).roundToInt())
        if (maxLag <= minLag + 2) return null
        val ac = DoubleArray(maxLag + 2)
        for (l in minLag - 1..maxLag + 1) {
            var s = 0.0
            for (t in 0 until n - l) s += env[t].toDouble() * env[t + l]
            ac[l] = s / (n - l)
        }
        var best = -1
        var bestScore = 0.0
        for (l in minLag..maxLag) {
            val bpm = 60.0 / (l * hopSec)
            // Leaning towards ordinary tempi, so a beat is not taken for twice or half its speed too easily.
            val octaves = ln(bpm / 120.0) / ln(2.0) / 0.8
            val score = ac[l] * exp(-0.5 * octaves * octaves)
            if (score > bestScore) { bestScore = score; best = l }
        }
        if (best < 0) return null
        val a = ac[best - 1]; val b = ac[best]; val c = ac[best + 1]
        val den = a - 2 * b + c
        val delta = if (den < -1e-12) (0.5 * (a - c) / den).coerceIn(-1.0, 1.0) else 0.0
        return best + delta
    }

    /** The sample, near [coarse], where the sound's loudness rises fastest (the start of the hit). */
    private fun snap(x: FloatArray, n: Int, rate: Double, coarse: Int): Int {
        val h = 33
        fun loud(i: Int): Float {
            val lo = max(0, i - 12)
            val hi = min(n - 1, i + 12)
            var s = 0f
            for (k in lo..hi) s += abs(x[k])
            return s / (hi - lo + 1)
        }
        val lo = max(h, coarse - (0.04 * rate).toInt())
        val hi = min(n - h - 1, coarse + (0.02 * rate).toInt())
        if (hi <= lo) return min(max(coarse, 0), n - 1)
        var best = coarse
        var top = -1f
        for (i in lo..hi) {
            val v = loud(i + h) - loud(i - h)
            if (v > top) { top = v; best = i }
        }
        return best
    }

    // ---- beats --------------------------------------------------------------------------------------------------

    /** The steps (of the onset strength) the beats fall on. */
    private fun track(env: FloatArray, period: Double, cancelled: () -> Boolean): List<Int> {
        val n = env.size
        val lo = max(1, (period * 0.5).roundToInt())
        val hi = max(lo + 1, (period * 2.0).roundToInt())
        // How much it costs for the gap to the last beat to differ from the period: none at the period itself.
        val tight = 100.0
        val pen = DoubleArray(hi - lo + 1) { val d = ln((lo + it) / period); tight * d * d }
        val cum = DoubleArray(n)
        val back = IntArray(n) { -1 }
        for (t in 0 until n) {
            if (t and 2047 == 0 && cancelled()) return emptyList()
            var best = Double.NEGATIVE_INFINITY
            var from = -1
            for (d in lo..hi) {
                val p = t - d
                if (p < 0) break
                val s = cum[p] - pen[d - lo]
                if (s > best) { best = s; from = p }
            }
            if (from >= 0 && best > 0) { cum[t] = env[t] + best; back[t] = from } else cum[t] = env[t].toDouble()
        }
        // The last beat: the last of the strong peaks of the score.
        val peaks = (1 until n - 1).filter { cum[it] >= cum[it - 1] && cum[it] > cum[it + 1] }
        if (peaks.isEmpty()) return emptyList()
        val median = peaks.map { cum[it] }.sorted().let { it[it.size / 2] }
        val end = peaks.lastOrNull { cum[it] >= 0.5 * median } ?: peaks.maxByOrNull { cum[it] }!!
        val beats = ArrayList<Int>()
        var t = end
        while (t >= 0) { beats += t; t = back[t] }
        beats.reverse()
        // Beats at the very start or end where nothing is going on are dropped.
        if (beats.size > 8) {
            val med = beats.map { env[it] }.sorted().let { it[it.size / 2] }
            var a = 0
            var b = beats.size
            while (b - a > 4 && env[beats[a]] < 0.4f * med) a++
            while (b - a > 4 && env[beats[b - 1]] < 0.4f * med) b--
            return beats.subList(a, b).toList()
        }
        return beats
    }
}
