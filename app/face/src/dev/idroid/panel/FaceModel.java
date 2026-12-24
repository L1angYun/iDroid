// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.content.res.AssetManager;

import org.opencv.core.Core;
import org.opencv.core.CvType;
import org.opencv.core.Mat;
import org.opencv.core.MatOfByte;
import org.opencv.core.MatOfDouble;
import org.opencv.core.Size;
import org.opencv.imgproc.Imgproc;
import org.opencv.objdetect.FaceDetectorYN;
import org.opencv.objdetect.FaceRecognizerSF;

import java.io.IOException;
import java.io.InputStream;
import java.util.Arrays;

/** Worker-owned YuNet and SFace models. All image buffers are scoped to one frame. */
public final class FaceModel implements FaceExtractor {
    private final FaceDetectorYN detector;
    private final FaceRecognizerSF recognizer;

    public FaceModel(Context c) throws IOException {
        System.loadLibrary("opencv_java4");
        MatOfByte model = new MatOfByte();
        MatOfByte config = new MatOfByte();
        try {
            config.create(0, 1, CvType.CV_8UC1);
            readModel(c.getAssets(), "face/detect.onnx", model);
            // Keep a lower detection threshold for rejecting additional faces.
            detector = FaceDetectorYN.create("onnx", model, config, new Size(480, 640),
                    0.75f, 0.3f, 500);
            readModel(c.getAssets(), "face/recognize.onnx", model);
            recognizer = FaceRecognizerSF.create("onnx", model, config);
        } finally {
            config.release();
            model.release();
        }
    }

    // AssetInputStream reports the remaining asset length. Stream into native
    // memory so loading SFace doesn't require a second model-sized Java array.
    private static void readModel(AssetManager assets, String path, MatOfByte model) throws IOException {
        try (InputStream in = assets.open(path, AssetManager.ACCESS_STREAMING)) {
            int size = in.available();
            if (size <= 0 || size > 64 * 1024 * 1024) throw new IOException("Invalid model size");
            model.alloc(size);
            byte[] chunk = new byte[64 * 1024];
            for (int at = 0; at < size;) {
                int n = in.read(chunk, 0, Math.min(chunk.length, size - at));
                if (n <= 0 || model.put(at, 0, chunk, 0, n) != n) {
                    throw new IOException("Incomplete model");
                }
                at += n;
            }
            if (in.read() != -1) throw new IOException("Invalid model size");
        }
    }

    // A previous camera session can still be draining its last frame on close.
    @Override public synchronized float[] extract(byte[] nv21, int width, int height, int clockwise)
            throws Exception {
        if (nv21 == null || width < 88 || height < 88 || ((width | height) & 1) != 0
                || (long) width * height / 2 * 3 != nv21.length
                || clockwise < 0 || clockwise > 270 || clockwise % 90 != 0) return null;

        Mat yuv = new Mat(), bgr = new Mat(), rotated = new Mat(), small = new Mat();
        Mat faces = new Mat(), aligned = new Mat(), features = new Mat();
        float[] points = new float[15];
        try {
            yuv.create(height + height / 2, width, CvType.CV_8UC1);
            if (yuv.put(0, 0, nv21) != nv21.length) return null;
            Imgproc.cvtColor(yuv, bgr, Imgproc.COLOR_YUV2BGR_NV21);
            Mat upright = bgr;
            if (clockwise != 0) {
                int code = clockwise == 90 ? Core.ROTATE_90_CLOCKWISE
                        : clockwise == 180 ? Core.ROTATE_180 : Core.ROTATE_90_COUNTERCLOCKWISE;
                Core.rotate(bgr, rotated, code);
                upright = rotated;
            }

            // Bound detection cost on larger camera streams. Align on the
            // original pixels so the recognizer retains full facial detail.
            Mat input = upright;
            int longest = Math.max(width, height);
            if (longest > 640) {
                double scale = 640.0 / longest;
                Imgproc.resize(upright, small, new Size(), scale, scale, Imgproc.INTER_AREA);
                input = small;
            }
            detector.setInputSize(input.size());
            detector.detect(input, faces);
            if (faces.rows() != 1 || faces.cols() != 15 || faces.type() != CvType.CV_32FC1) return null;
            faces.get(0, 0, points);
            if (!frontal(points, input.cols(), input.rows())) return null;
            if (input != upright) {
                float sx = (float) upright.cols() / input.cols();
                float sy = (float) upright.rows() / input.rows();
                for (int i = 0; i < 14; i += 2) {
                    points[i] *= sx;
                    points[i + 1] *= sy;
                }
                faces.put(0, 0, points);
            }
            recognizer.alignCrop(upright, faces, aligned);
            if (aligned.empty() || !clearFace(aligned)) return null;
            recognizer.feature(aligned, features);
            if (features.type() != CvType.CV_32FC1 || features.total() != 128) return null;
            float[] vector = new float[128];
            features.get(0, 0, vector);
            double squared = 0;
            for (float v : vector) squared += (double) v * v;
            if (!Double.isFinite(squared) || squared <= 0) {
                Arrays.fill(vector, 0);
                return null;
            }
            double norm = Math.sqrt(squared);
            for (int i = 0; i < vector.length; i++) vector[i] = (float) (vector[i] / norm);
            return vector;
        } finally {
            Arrays.fill(points, 0);
            features.release();
            aligned.release();
            faces.release();
            small.release();
            rotated.release();
            bgr.release();
            yuv.release();
        }
    }

    // YuNet returns a box, two eyes, nose, two mouth corners and a confidence.
    // These checks filter pose and framing only. They cannot establish liveness.
    private static boolean frontal(float[] p, int width, int height) {
        for (float value : p) if (!Float.isFinite(value)) return false;
        float x = p[0], y = p[1], w = p[2], h = p[3];
        if (p[14] < 0.90f || x < 0 || y < 0 || x + w > width || y + h > height
                || w < Math.max(88, 0.23f * Math.min(width, height)) || h < 100
                || w > 0.88f * width || h > 0.90f * height
                || Math.abs(x + w / 2 - width / 2f) > 0.22f * width
                || Math.abs(y + h / 2 - height / 2f) > 0.22f * height) return false;
        float eyes = p[6] - p[4];
        float eyeX = (p[4] + p[6]) / 2, eyeY = (p[5] + p[7]) / 2;
        float mouthX = (p[10] + p[12]) / 2, mouthY = (p[11] + p[13]) / 2;
        float span = mouthY - eyeY;
        return eyes >= 0.30f * w && Math.abs(p[7] - p[5]) <= 0.28f * eyes
                && span >= 0.20f * h && p[12] - p[10] >= 0.15f * w
                && Math.abs(p[8] - eyeX) <= 0.23f * eyes
                && Math.abs(p[8] - mouthX) <= 0.23f * eyes
                && p[9] > eyeY + 0.25f * span && p[9] < eyeY + 0.85f * span;
    }

    // Compare contrast and edge strength at SFace's fixed alignment size.
    private static boolean clearFace(Mat aligned) {
        Mat gray = new Mat(), edges = new Mat();
        MatOfDouble mean = new MatOfDouble(), deviation = new MatOfDouble();
        try {
            Imgproc.cvtColor(aligned, gray, Imgproc.COLOR_BGR2GRAY);
            Core.meanStdDev(gray, mean, deviation);
            double light = mean.get(0, 0)[0];
            if (light < 32 || light > 225 || deviation.get(0, 0)[0] < 14) return false;
            Imgproc.Laplacian(gray, edges, CvType.CV_16S);
            Core.meanStdDev(edges, mean, deviation);
            return deviation.get(0, 0)[0] >= 7;
        } finally {
            deviation.release();
            mean.release();
            edges.release();
            gray.release();
        }
    }
}
