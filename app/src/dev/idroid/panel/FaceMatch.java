// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Cosine similarity on normalized SFace descriptors. No liveness or identity assurance. */
final class FaceMatch {
    private FaceMatch() {}

    private static boolean valid(float[] v) {
        if (v == null || v.length != 128) return false;
        double norm = 0;
        for (float value : v) norm += (double)value * value;
        return Math.abs(norm - 1) < 0.001;
    }

    private static double similarity(float[] a, float[] b) {
        double dot = 0;
        for (int i = 0; i < a.length; i++) dot += (double)a[i] * b[i];
        return dot;
    }

    static boolean consistent(float[][] samples, int count, float[] next) {
        if (samples == null || samples.length != 3 || count < 0 || count >= samples.length
                || !valid(next)) return false;
        for (int i = 0; i < count; i++) {
            if (!valid(samples[i]) || similarity(samples[i], next) < 0.60) return false;
        }
        return true;
    }

    // Require agreement with two independent enrollment frames. These thresholds
    // are conservative app defaults, not a calibrated false acceptance rate.
    static boolean matches(float[][] samples, float[] next) {
        if (samples == null || samples.length != 3 || !valid(next)) return false;
        int votes = 0;
        for (float[] sample : samples) {
            if (!valid(sample)) return false;
            if (similarity(sample, next) >= 0.53) votes++;
        }
        return votes >= 2;
    }
}
