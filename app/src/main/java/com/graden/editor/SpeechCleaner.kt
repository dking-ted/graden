package com.graden.editor

import android.content.Context
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Finds what to cut out of a clip's speech: the silences between sentences, and the filler words (um, uh…). It only
 * finds them; the editor makes the cuts (see EditorViewModel.cleanSpeech).
 *
 *  - Silences: where someone speaks is told by Silero VAD (the voice finder that the captions use) when it is on the
 *    phone, else by loudness. Every stretch without speech longer than the chosen length is cut, leaving a short
 *    natural pause around the speech.
 *  - Filler words: Whisper's words with their times, asked in a way that makes it keep the "um"s it would otherwise
 *    tidy away. English only. Whisper still misses some, so this finds most fillers, not all.
 */
object SpeechCleaner {
    /** What to cut: pairs of [from, to) in the clip's source time (µs), in order and apart; and what they are. */
    class Plan(val cuts: List<LongArray>, val silenceUs: Long, val fillers: Int)

    private val FILLERS = setOf("um", "umm", "uh", "uhh", "uhm", "er", "erm", "ah", "ahh", "hmm", "hm", "mm", "mmm", "eh")

    /** Whisper keeps hesitations when the text it is shown before the sound has them. */
    private const val FILLER_PROMPT = "Umm, let me think like, hmm... Okay, here's what I'm, like, thinking. Uh, so, yeah."

    private const val PAD_US = 150_000L        // kept around speech, so a cut never touches a word
    private const val MIN_KEPT_US = 100_000L   // a piece between two cuts shorter than this goes with the cuts
    private const val MIN_CUT_US = 60_000L

    @Volatile private var stop = false

    /** Stops an analysis in progress (from any thread). */
    fun cancel() { stop = true; Whisper.cancel() }

    private fun fail(message: String): Nothing = throw IllegalStateException(message)

    /**
     * The cuts for [uri] between [inUs] and [outUs] (source time). Throws an [IllegalStateException] with a sentence
     * for the person when there is nothing to work with; null when cancelled.
     */
    fun plan(
        context: Context, uri: String, inUs: Long, outUs: Long,
        silence: Boolean, minGapUs: Long, fillers: Boolean,
        progress: (Float) -> Unit,
    ): Plan? {
        stop = false
        val app = context.applicationContext
        val pcm = Captioner.decode(app, uri, inUs, outUs) ?: fail("This clip has no sound to listen to")
        if (pcm.size < Captioner.RATE) fail("This clip is too short to clean up")
        progress(0.08f)
        fun us(sample: Int) = inUs + sample.toLong() * 1_000_000L / Captioner.RATE
        val spans = voiced(app, pcm)
        if (stop) return null
        progress(0.2f)
        if (spans.isEmpty()) fail("No speech found in this clip")

        val cuts = ArrayList<LongArray>()
        var silent = 0L
        if (silence) {
            // Each stretch of speech, a little wider on both sides, and what lies between them.
            val speech = ArrayList<LongArray>()
            for (i in 0 until spans.size / 2) {
                val a = max(inUs, us(spans[2 * i]) - PAD_US)
                val b = min(outUs, us(spans[2 * i + 1]) + PAD_US)
                val last = speech.lastOrNull()
                if (last != null && a <= last[1]) last[1] = max(last[1], b) else speech += longArrayOf(a, b)
            }
            var at = inUs
            for (s in speech) {
                if (s[0] - at > minGapUs) cuts += longArrayOf(at, s[0])
                at = max(at, s[1])
            }
            if (outUs - at > minGapUs) cuts += longArrayOf(at, outUs)
            silent = cuts.sumOf { it[1] - it[0] }
        }

        var removedFillers = 0
        if (fillers) {
            if (!Whisper.available) fail("Filler words need an ARM phone")
            val (file, aheads) = CaptionModels.whisper(app) ?: fail("Get a speech model first (Captions, Download)")
            val voice = Captioner.Voice.pack(pcm, spans, null)
            if (voice.audio.isNotEmpty()) {
                val json = Whisper.Model(file.path, aheads).use { m ->
                    if (!m.ok) fail("The speech model couldn't be loaded (not enough memory?)")
                    m.transcribe(voice.audio, "en", FILLER_PROMPT) { p -> progress(0.2f + 0.75f * p / 100f) }
                } ?: return null
                if (stop) return null
                val words = Captioner.timedWords(json, voice::toOriginalUs)
                for ((i, w) in words.withIndex()) {
                    val norm = w.first.lowercase().filter { it.isLetter() }
                    if (norm !in FILLERS) continue
                    // Not into the words on either side of it.
                    val before = if (i > 0) inUs + words[i - 1].third else inUs
                    val after = if (i < words.size - 1) inUs + words[i + 1].second else outUs
                    val a = max(inUs + w.second - 40_000L, before)
                    val b = min(inUs + w.third + 40_000L, after)
                    if (b - a >= MIN_CUT_US) { cuts += longArrayOf(a, b); removedFillers++ }
                }
            }
        }
        if (stop) return null
        progress(0.97f)

        // Cuts in order; overlapping ones, and ones with only a sliver between them, become one.
        cuts.sortBy { it[0] }
        val merged = ArrayList<LongArray>()
        for (c in cuts) {
            val a = max(inUs, c[0])
            val b = min(outUs, c[1])
            if (b - a < MIN_CUT_US) continue
            val last = merged.lastOrNull()
            if (last != null && a - last[1] < MIN_KEPT_US) last[1] = max(last[1], b) else merged += longArrayOf(a, b)
        }
        if (merged.isNotEmpty()) {
            if (merged.first()[0] - inUs < MIN_KEPT_US) merged.first()[0] = inUs
            if (outUs - merged.last()[1] < MIN_KEPT_US) merged.last()[1] = outUs
        }
        // Never everything.
        if (merged.size == 1 && merged[0][0] <= inUs && merged[0][1] >= outUs) fail("Nothing would be left of this clip")
        return Plan(merged, silent.coerceAtMost(merged.sumOf { it[1] - it[0] }), removedFillers)
    }

    // ------------------------------------------------------------------ where someone speaks

    /** Start, end sample pairs of the speech in 16 kHz mono [pcm]: Silero VAD where it is here, else loudness. */
    private fun voiced(context: Context, pcm: FloatArray): IntArray {
        CaptionModels.vad(context)?.takeIf { Whisper.available }?.let { vad -> Whisper.voice(vad, pcm)?.let { return it } }
        return byLoudness(pcm)
    }

    /** Stretches that are well above the room's noise, closing gaps under 0.3 s and dropping blips under 0.15 s. */
    private fun byLoudness(pcm: FloatArray): IntArray {
        val frame = Captioner.RATE / 50   // 20 ms
        val n = pcm.size / frame
        if (n < 10) return IntArray(0)
        val rms = FloatArray(n) { f ->
            var s = 0.0
            for (i in f * frame until (f + 1) * frame) s += pcm[i].toDouble() * pcm[i]
            sqrt(s / frame).toFloat()
        }
        val floor = rms.sortedArray()[n / 10]
        val limit = max(floor * 3f, 0.006f)
        val spans = ArrayList<IntArray>()
        var start = -1
        for (f in 0..n) {
            val loud = f < n && rms[f] > limit
            if (loud && start < 0) start = f
            if (!loud && start >= 0) { spans += intArrayOf(start, f); start = -1 }
        }
        val joined = ArrayList<IntArray>()
        for (s in spans) {
            val last = joined.lastOrNull()
            if (last != null && s[0] - last[1] < 15) last[1] = s[1] else joined += intArrayOf(s[0], s[1])
        }
        val kept = joined.filter { it[1] - it[0] >= 8 }
        val out = IntArray(kept.size * 2)
        for ((i, s) in kept.withIndex()) { out[2 * i] = s[0] * frame; out[2 * i + 1] = s[1] * frame }
        return out
    }
}
