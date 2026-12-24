// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

/** Descriptor-only checks, without camera data. */
public final class FaceMatchTest {
    private static float[] vector(float x, float y) {
        float[] v = new float[128];
        v[0] = x;
        v[1] = y;
        return v;
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    public static void main(String[] args) {
        float[] a = vector(1, 0), b = vector(0, 1), c = vector(.8f, .6f);
        float[][] rows = new float[3][];
        check(FaceMatch.consistent(rows, 0, a));
        rows[0] = a;
        check(!FaceMatch.consistent(rows, 1, b));
        check(FaceMatch.consistent(rows, 1, c));
        rows[1] = c;
        check(!FaceMatch.matches(rows, a));
        rows[2] = a.clone();
        check(FaceMatch.matches(rows, a));
        check(FaceMatch.matches(rows, c));
        check(!FaceMatch.matches(rows, b));
        check(!FaceMatch.consistent(rows, 3, a));
        for (float[] bad : new float[][]{null, {}, new float[128], vector(Float.NaN, 0),
                vector(Float.POSITIVE_INFINITY, 0), vector(2, 0)}) {
            check(!FaceMatch.consistent(rows, 0, bad));
            check(!FaceMatch.matches(rows, bad));
            check(!FaceMatch.matches(new float[][]{a, a, bad}, a));
        }
        System.out.println("FaceMatchTest: ok");
    }
}
