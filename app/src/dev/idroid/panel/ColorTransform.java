// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.os.Build;
import android.util.Log;
import android.view.SurfaceControl;
import android.view.SurfaceView;

import org.lsposed.hiddenapibypass.HiddenApiBypass;

import java.util.Arrays;

/**
 * The display's colour matrix from iOS (Night Shift, True Tone: kernel/hostlink.h color_matrix),
 * applied to linear RGB. Keep the parent layer's transform for the canvas and older hosts.
 * A GPU frame that already includes the transform needs a neutral parent instead.
 */
final class ColorTransform {
    private static final String TAG = "iDroidColor";
    private static final float[] NO_TRANSLATION = {0, 0, 0};
    private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};

    private final PanelView owner;
    private float[] matrix = IDENTITY;  // row-major, out = m · in
    private float[] applied;
    private SurfaceView target;
    private boolean failed;

    ColorTransform(PanelView owner) {
        this.owner = owner;
    }

    synchronized void set(float[] m) {
        // The panel's own calibration (about 0.998 on the diagonal, Night Shift off) is no change.
        if (m == null) m = IDENTITY;
        boolean neutral = true;
        for (int i = 0; i < 9; i++) neutral &= Math.abs(m[i] - IDENTITY[i]) < 0.01f;
        if (neutral) m = IDENTITY;
        if (Arrays.equals(matrix, m)) return;
        matrix = neutral ? IDENTITY : m.clone();
        sync();
    }

    /** The view that shows the panel now (the phone's, or an external display's). */
    synchronized void target(SurfaceView view) {
        target = view;
        applied = null;  // even the same view may have a new SurfaceControl
        failed = false;
        sync();
    }

    synchronized void sync() {
        if (Build.VERSION.SDK_INT < 29 || target == null) return;
        float[] m = DisplayLink.panelColor(owner, matrix) ? IDENTITY : matrix;
        if (failed || Arrays.equals(applied, m)) return;
        SurfaceControl sc = target.getSurfaceControl();
        if (sc == null || !sc.isValid()) return;
        // SurfaceFlinger reads the nine floats column by column.
        float[] columns = {m[0], m[3], m[6], m[1], m[4], m[7], m[2], m[5], m[8]};
        try (SurfaceControl.Transaction t = new SurfaceControl.Transaction()) {
            HiddenApiBypass.invoke(SurfaceControl.Transaction.class, t, "setColorTransform", sc, columns,
                    NO_TRANSLATION);
            // A hardware composer may take a layer's colour transform and not apply it (Qualcomm's
            // on SM8850: the screen stayed neutral while screenshots, composed by SurfaceFlinger,
            // were tinted). A rounded corner, which the GPU's layer inherits and no composer
            // draws, has SurfaceFlinger compose the panel itself while the colour is changed.
            HiddenApiBypass.invoke(SurfaceControl.Transaction.class, t, "setCornerRadius", sc,
                    m == IDENTITY ? 0f : 1f);
            t.apply();
            applied = m;
        } catch (Throwable e) {
            failed = true;
            Log.w(TAG, "the layer's colour transform cannot be set", e);
        }
    }
}
