// SPDX-License-Identifier: GPL-3.0-only
package com.graden.editor.cinema;

import android.app.ActivityManager;
import android.content.Context;
import android.content.SharedPreferences;
import java.io.BufferedReader;
import java.io.FileReader;

/**
 * How hard Cinema may push this phone. "Light" is for phones that run the AI models on the CPU and have a slow one
 * (for example a Helio G81 with 8 GB): fewer frames analysed, a smaller matte, smaller queues, fewer threads per
 * model, and a cheaper preview. "Full" is the original behaviour. Auto picks one; the user can override it.
 */
public final class Tier {
    /** The user's choices, in the order the Phone mode switch shows them. */
    public static final int AUTO = 0, LIGHT = 1, FAST = 2, TURBO = 3, FULL = 4;
    private static volatile int mode = -1;
    private static volatile int detected = -1;

    private static SharedPreferences prefs(Context c) { return c.getApplicationContext().getSharedPreferences("cinema_tier", Context.MODE_PRIVATE); }

    /** The user's choice: AUTO, LIGHT or FULL. */
    public static int mode(Context c) {
        int m = mode;
        if (m < 0) { m = Math.max(0, Math.min(FULL, prefs(c).getInt("level", AUTO))); mode = m; }
        return m;
    }

    public static void setMode(Context c, int m) {
        m = Math.max(0, Math.min(FULL, m));
        prefs(c).edit().putInt("level", m).apply();
        mode = m;
    }

    /** The level in force: LIGHT, FAST, TURBO or FULL. Auto is FAST on a weak phone and FULL on any other. */
    public static int level(Context c) {
        int m = mode(c);
        if (m != AUTO) return m;
        if (detected < 0) detected = detect(c) ? 1 : 0;
        return detected == 1 ? FAST : FULL;
    }

    /** True when Cinema should run in a lighter form (anything but FULL). */
    public static boolean light(Context c) { return level(c) != FULL; }

    /** About how many video frames a second get analysed; 0 means every frame. */
    public static float targetFps(Context c) {
        switch (level(c)) {
            case LIGHT: return 12f;
            case FAST: return 8f;
            case TURBO: return 5f;
            default: return 0f;
        }
    }

    /** How many analysed frames in a row may reuse the last depth instead of running the depth model. */
    public static int depthHold(Context c) {
        switch (level(c)) {
            case FAST: return 2;
            case TURBO: return 3;
            default: return 0;
        }
    }

    /** The object detector runs on every this-many analysed frames. */
    public static int detectEvery(Context c) {
        switch (level(c)) {
            case FAST: return 4;
            case TURBO: return 6;
            default: return 2;
        }
    }

    private static boolean detect(Context c) {
        try {
            // A phone with a supported NPU does the heavy work there; nothing to lighten.
            if (com.graden.editor.CinemaModels.hexagon != null) return false;
            ActivityManager am = (ActivityManager) c.getSystemService(Context.ACTIVITY_SERVICE);
            ActivityManager.MemoryInfo mi = new ActivityManager.MemoryInfo();
            am.getMemoryInfo(mi);
            double gb = mi.totalMem / 1e9;
            if (am.isLowRamDevice() || gb < 5.5) return true;
            long khz = maxCpuKhz();
            // If the speed can't be read, stay on the safe side.
            if (khz <= 0) return true;
            return khz < 2_600_000L;
        } catch (Throwable e) {
            return true;
        }
    }

    /** The fastest core's top speed in kHz, or 0 if the phone won't say. */
    private static long maxCpuKhz() {
        long best = 0;
        int n = Math.max(1, Runtime.getRuntime().availableProcessors());
        for (int i = 0; i < n; i++) {
            for (String leaf : new String[]{"cpuinfo_max_freq", "scaling_max_freq"}) {
                try (BufferedReader r = new BufferedReader(new FileReader("/sys/devices/system/cpu/cpu" + i + "/cpufreq/" + leaf))) {
                    String line = r.readLine();
                    if (line != null) { best = Math.max(best, Long.parseLong(line.trim())); break; }
                } catch (Throwable ignored) { }
            }
        }
        return best;
    }
}
