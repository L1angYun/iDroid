// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.content.Context;

/** Optional local engine. Keep the basic APK independent of OpenCV and model downloads. */
interface FaceExtractor {
    float[] extract(byte[] nv21, int width, int height, int clockwise) throws Exception;

    static boolean available() {
        try {
            Class.forName(Engine.NAME, false, FaceExtractor.class.getClassLoader());
            return true;
        } catch (ClassNotFoundException | LinkageError missing) {
            return false;
        }
    }

    static FaceExtractor get(Context context) throws Exception {
        synchronized (Engine.class) {
            if (Engine.instance == null) {
                Engine.instance = Class.forName(Engine.NAME).asSubclass(FaceExtractor.class)
                        .getConstructor(Context.class).newInstance(context.getApplicationContext());
            }
            return Engine.instance;
        }
    }

    final class Engine {
        private static final String NAME = FaceExtractor.class.getPackage().getName() + ".FaceModel";
        private static FaceExtractor instance;
        private Engine() {}
    }
}
