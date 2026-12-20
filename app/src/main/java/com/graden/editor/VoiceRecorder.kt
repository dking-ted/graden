package com.graden.editor

import android.content.Context
import android.media.MediaRecorder
import android.os.Build
import java.io.File

/** Records the microphone to an AAC file (.m4a) in the app's own storage, for a voice-over. */
class VoiceRecorder(private val context: Context) {
    private var rec: MediaRecorder? = null
    private var file: File? = null

    /** Starts recording; false if the microphone could not be opened (in use, or no permission). */
    fun start(): Boolean {
        val dir = File(context.filesDir, "voiceovers").apply { mkdirs() }
        val f = File(dir, "voice_${System.currentTimeMillis()}.m4a")
        val r = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
        return try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioChannels(1)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(128_000)
            r.setOutputFile(f.absolutePath)
            r.prepare()
            r.start()
            rec = r
            file = f
            true
        } catch (e: Exception) {
            runCatching { r.release() }
            f.delete()
            false
        }
    }

    /** Stops and returns the recording; null if it was too short to keep (the recorder refuses under about a second). */
    fun stop(): File? {
        val r = rec ?: return null
        rec = null
        val f = file
        file = null
        val ok = runCatching { r.stop() }.isSuccess
        runCatching { r.release() }
        if (ok && f != null && f.length() > 0) return f
        f?.delete()
        return null
    }

    /** Throws the recording away. */
    fun cancel() {
        val r = rec ?: return
        rec = null
        runCatching { r.stop() }
        runCatching { r.release() }
        file?.delete()
        file = null
    }
}
