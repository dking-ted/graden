// SPDX-License-Identifier: GPL-3.0-only
package com.graden.editor.cinema;

import android.content.Context;
import android.graphics.Bitmap;
import android.media.MediaCodec;
import android.media.MediaExtractor;
import android.media.MediaFormat;
import android.net.Uri;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs the person-matting AI over the part of a video a clip plays and saves every frame's matte. Only the bundled
 * models are used, so it works offline. Each frame's matte is written at the time it has in the file.
 */
public final class MatteRun {
    public interface Progress { void update(float fraction); }

    /** Returns the number of frames saved. [edge] is 960, 1280 or 1920 (the long side the AI works at). */
    public static int run(Context c, Uri input, long fromUs, long toUs, int edge, File target, AtomicBoolean cancel, Progress progress) throws Exception {
        VideoInfo info = VideoInfo.read(c, input);
        int[] size = info.outputSize(edge);
        MediaExtractor ex = new MediaExtractor();
        MediaCodec decoder = null;
        com.graden.editor.MatteWriter writer = null;
        boolean ok = false;
        try (AiEngine ai = new AiEngine(c, true); GlRenderer gl = new GlRenderer(c, size[0], size[1])) {
            ex.setDataSource(c, input, null);
            ex.selectTrack(info.videoTrack);
            long base = Math.max(0, ex.getSampleTime());
            MediaFormat fmt = ex.getTrackFormat(info.videoTrack);
            fmt.setInteger(MediaFormat.KEY_ROTATION, 0);
            ex.seekTo(Math.max(0, fromUs + base), MediaExtractor.SEEK_TO_PREVIOUS_SYNC);
            decoder = MediaCodec.createDecoderByType(info.mime);
            decoder.configure(fmt, gl.decoderSurface(), null, 0);
            decoder.start();
            boolean fed = false, done = false;
            long active = android.os.SystemClock.elapsedRealtime();
            long span = Math.max(1, toUs - fromUs);
            MediaCodec.BufferInfo b = new MediaCodec.BufferInfo();
            while (!done) {
                if (cancel.get()) throw new InterruptedException("Cancelled");
                boolean advanced = false;
                if (!fed) {
                    int ix = decoder.dequeueInputBuffer(1000);
                    if (ix >= 0) {
                        ByteBuffer buf = decoder.getInputBuffer(ix);
                        int n = ex.readSampleData(buf, 0);
                        if (n < 0) { decoder.queueInputBuffer(ix, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); fed = true; }
                        else { decoder.queueInputBuffer(ix, 0, n, ex.getSampleTime(), 0); ex.advance(); }
                        advanced = true;
                    }
                }
                int ix = decoder.dequeueOutputBuffer(b, 10000);
                if (ix >= 0) {
                    boolean frame = b.size > 0;
                    long us = b.presentationTimeUs - base;
                    done = (b.flags & MediaCodec.BUFFER_FLAG_END_OF_STREAM) != 0;
                    // Frames before the clip's start are decoded (they are needed to reach it) but not used.
                    boolean wanted = frame && us >= fromUs - 1000 && us <= toUs + 1000;
                    decoder.releaseOutputBuffer(ix, frame);
                    if (frame && us > toUs + 1000) done = true;
                    if (wanted) {
                        gl.awaitFrame(info.rotation);
                        Bitmap image = gl.analysisBitmap(edge);
                        byte[] alpha = ai.matteOnly(image);
                        image.recycle();
                        if (writer == null) writer = new com.graden.editor.MatteWriter(target, ai.matteW, ai.matteH);
                        writer.add(us, alpha);
                        progress.update(Math.min(0.99f, (us - fromUs) / (float) span));
                    }
                    advanced = true;
                } else if (ix == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) advanced = true;
                if (advanced) active = android.os.SystemClock.elapsedRealtime();
                else if (android.os.SystemClock.elapsedRealtime() - active > 30000) throw new IOException("Decoder timed out");
            }
            if (writer == null || writer.getCount() == 0) throw new IOException("No frames in this part of the clip");
            int n = writer.getCount();
            writer.finish();
            ok = true;
            return n;
        } finally {
            if (!ok && writer != null) writer.abort();
            if (decoder != null) { try { decoder.stop(); } catch (Exception ignored) { } decoder.release(); }
            ex.release();
        }
    }
}
