// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.ImageFormat;
import android.graphics.Matrix;
import android.graphics.SurfaceTexture;
import android.hardware.camera2.CameraAccessException;
import android.hardware.camera2.CameraCaptureSession;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraDevice;
import android.hardware.camera2.CameraManager;
import android.hardware.camera2.CaptureRequest;
import android.hardware.camera2.params.StreamConfigurationMap;
import android.hardware.display.DisplayManager;
import android.media.Image;
import android.media.ImageReader;
import android.os.Build;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.Display;
import android.view.Surface;
import android.view.TextureView;

import java.nio.ByteBuffer;
import java.util.Arrays;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** One foreground front-camera session. The owner checks consent and closes it on leaving. */
final class FaceCamera implements AutoCloseable, TextureView.SurfaceTextureListener, DisplayManager.DisplayListener {
    interface Listener {
        /** Serial worker callback. Unmirrored sensor pixels, borrowed only until this method returns. */
        void onFrame(byte[] nv21, int width, int height, int clockwise);
        /** Main thread, once, if the session could not start or was interrupted. */
        void onUnavailable();
    }

    private final Context context;
    private final TextureView preview;
    private final Listener listener;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final DisplayManager displays;
    private final HandlerThread capture = new HandlerThread("face-camera");
    private final ExecutorService inference = Executors.newSingleThreadExecutor(r -> new Thread(r, "face-frame"));
    private final Runnable timeout = this::unavailable;
    private Handler worker;
    private boolean started, attached;
    private volatile boolean closed, busy;
    private volatile int displayDegrees;
    private volatile Size size; // publishes the sensor orientation to the main-thread transform

    // Camera resources belong to the capture thread, including asynchronous close.
    private boolean opening, disableAutoRotation;
    private CameraDevice camera;
    private CameraCaptureSession session;
    private ImageReader reader;
    private Surface surface;
    private int sensorDegrees;
    private long nextFrame;
    private byte[] pixels;

    FaceCamera(Context context, TextureView preview, Listener listener) {
        this.context = context.getApplicationContext();
        this.preview = preview;
        this.listener = listener;
        displays = context.getSystemService(DisplayManager.class);
    }

    void start() {
        if (started || closed) return;
        started = true;
        if (context.checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            main.post(this::unavailable);
            return;
        }
        capture.start();
        worker = new Handler(capture.getLooper());
        main.postDelayed(timeout, 8000);
        if (displays != null) displays.registerDisplayListener(this, main);
        preview.setSurfaceTextureListener(this);
        SurfaceTexture texture = preview.getSurfaceTexture();
        if (texture != null) onSurfaceTextureAvailable(texture, preview.getWidth(), preview.getHeight());
    }

    @Override public void onSurfaceTextureAvailable(SurfaceTexture texture, int width, int height) {
        if (closed || attached) return;
        attached = true;
        transform();
        worker.post(() -> open(texture));
    }

    @Override public void onSurfaceTextureSizeChanged(SurfaceTexture texture, int width, int height) { transform(); }
    @Override public void onSurfaceTextureUpdated(SurfaceTexture texture) { }
    @Override public boolean onSurfaceTextureDestroyed(SurfaceTexture texture) {
        main.post(this::unavailable);
        return true;
    }

    @Override public void onDisplayChanged(int id) { transform(); }
    @Override public void onDisplayAdded(int id) { }
    @Override public void onDisplayRemoved(int id) { }

    private void transform() {
        if (closed) return;
        Display display = preview.getDisplay();
        int degrees = display == null ? 0 : 90 * display.getRotation();
        displayDegrees = degrees;
        int width = preview.getWidth(), height = preview.getHeight();
        if (size == null || width == 0 || height == 0) return;
        // Camera2 already applies sensor orientation and front mirroring to TextureView.
        // Undo its stretch, fill the view about the center, then compensate display rotation.
        boolean swap = sensorDegrees % 180 != 0;
        float w = swap ? size.getHeight() : size.getWidth();
        float h = swap ? size.getWidth() : size.getHeight();
        float fill = degrees % 180 == 0 ? Math.max(width / w, height / h) : Math.max(width / h, height / w);
        Matrix matrix = new Matrix();
        matrix.setScale(w * fill / width, h * fill / height, width / 2f, height / 2f);
        matrix.postRotate(-degrees, width / 2f, height / 2f);
        preview.setTransform(matrix);
    }

    private static Size commonSize(StreamConfigurationMap map) {
        if (map == null) return null;
        Size[] textures = map.getOutputSizes(SurfaceTexture.class);
        Size[] yuv = map.getOutputSizes(ImageFormat.YUV_420_888);
        if (textures == null || yuv == null) return null;
        Size best = null;
        int score = Integer.MAX_VALUE;
        for (Size candidate : yuv) {
            int w = candidate.getWidth(), h = candidate.getHeight();
            if ((w | h) % 2 != 0 || w < 320 || h < 240 || w > 1280 || h > 960
                    || !Arrays.asList(textures).contains(candidate)) continue;
            if (w == 640 && h == 480) return candidate;
            int distance = Math.abs(w - 1280) + Math.abs(h - 720);
            if (distance < score) {
                score = distance;
                best = candidate;
            }
        }
        return best;
    }

    private void open(SurfaceTexture texture) {
        if (closed) return;
        try {
            CameraManager manager = context.getSystemService(CameraManager.class);
            if (manager != null) for (String id : manager.getCameraIdList()) {
                CameraCharacteristics info = manager.getCameraCharacteristics(id);
                Integer facing = info.get(CameraCharacteristics.LENS_FACING);
                Integer orientation = info.get(CameraCharacteristics.SENSOR_ORIENTATION);
                if (facing == null || facing != CameraCharacteristics.LENS_FACING_FRONT || orientation == null) continue;
                Size selected = commonSize(info.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP));
                if (selected == null) continue;
                if (Build.VERSION.SDK_INT >= 31) {
                    int[] modes = info.get(CameraCharacteristics.SCALER_AVAILABLE_ROTATE_AND_CROP_MODES);
                    if (modes != null) for (int mode : modes)
                        if (mode == CaptureRequest.SCALER_ROTATE_AND_CROP_NONE) disableAutoRotation = true;
                }
                sensorDegrees = orientation;
                size = selected;
                main.post(this::transform);
                int w = size.getWidth(), h = size.getHeight();
                texture.setDefaultBufferSize(w, h);
                surface = new Surface(texture);
                reader = ImageReader.newInstance(w, h, ImageFormat.YUV_420_888, 3);
                reader.setOnImageAvailableListener(this::frame, worker);
                pixels = new byte[w * h * 3 / 2];
                if (closed) return;
                opening = true;
                manager.openCamera(id, state, worker);
                return;
            }
        } catch (CameraAccessException | RuntimeException unavailable) {
            opening = false;
        }
        main.post(this::unavailable);
    }

    private final CameraDevice.StateCallback state = new CameraDevice.StateCallback() {
        @SuppressWarnings("deprecation")
        @Override public void onOpened(CameraDevice device) {
            opening = false;
            camera = device;
            if (closed) { release(); return; }
            try {
                device.createCaptureSession(Arrays.asList(surface, reader.getSurface()), configured, worker);
            } catch (CameraAccessException | RuntimeException failure) {
                main.post(FaceCamera.this::unavailable);
            }
        }

        @Override public void onDisconnected(CameraDevice device) {
            opening = false;
            camera = device;
            if (closed) release();
            else main.post(FaceCamera.this::unavailable);
        }

        @Override public void onError(CameraDevice device, int error) { onDisconnected(device); }
    };

    private final CameraCaptureSession.StateCallback configured = new CameraCaptureSession.StateCallback() {
        @Override public void onConfigured(CameraCaptureSession ready) {
            if (closed) { ready.close(); return; }
            session = ready;
            try {
                CaptureRequest.Builder request = camera.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW);
                request.addTarget(surface);
                request.addTarget(reader.getSurface());
                if (Build.VERSION.SDK_INT >= 31 && disableAutoRotation)
                    request.set(CaptureRequest.SCALER_ROTATE_AND_CROP, CaptureRequest.SCALER_ROTATE_AND_CROP_NONE);
                ready.setRepeatingRequest(request.build(), null, worker);
            } catch (CameraAccessException | RuntimeException failure) {
                main.post(FaceCamera.this::unavailable);
            }
        }

        @Override public void onConfigureFailed(CameraCaptureSession failed) {
            main.post(FaceCamera.this::unavailable);
        }
    };

    private void frame(ImageReader source) {
        if (closed || reader != source) return;
        // Drain the reader even when inference is slow, so the preview keeps running.
        try (Image image = source.acquireLatestImage()) {
            long now = SystemClock.elapsedRealtime();
            if (image == null || busy || now < nextFrame) return;
            int w = image.getWidth(), h = image.getHeight();
            if (w != size.getWidth() || h != size.getHeight()) {
                main.post(this::unavailable);
                return;
            }
            Image.Plane[] planes = image.getPlanes();
            copy(planes[0], pixels, 0, w, h, 1);
            copy(planes[2], pixels, w * h, w / 2, h / 2, 2);
            copy(planes[1], pixels, w * h + 1, w / 2, h / 2, 2);
            if (nextFrame == 0) main.removeCallbacks(timeout);
            nextFrame = now + 200;
            // ImageReader does not receive the front-camera transform applied to the preview.
            int clockwise = (sensorDegrees + displayDegrees) % 360;
            busy = true;
            inference.execute(() -> {
                try {
                    if (!closed) listener.onFrame(pixels, w, h, clockwise);
                } catch (RuntimeException | LinkageError failure) {
                    main.post(this::unavailable);
                } finally {
                    Arrays.fill(pixels, (byte) 0);
                    busy = false;
                }
            });
        } catch (RuntimeException failure) {
            if (!busy) Arrays.fill(pixels, (byte) 0);
            main.post(this::unavailable);
        }
    }

    private static void copy(Image.Plane plane, byte[] dst, int offset, int width, int height, int step) {
        ByteBuffer src = plane.getBuffer();
        int first = src.position(), row = plane.getRowStride(), pixel = plane.getPixelStride();
        for (int y = 0; y < height; y++) {
            int start = first + y * row;
            if (pixel == 1 && step == 1) {
                src.position(start);
                src.get(dst, offset, width);
            } else {
                for (int x = 0; x < width; x++) dst[offset + x * step] = src.get(start + x * pixel);
            }
            offset += width * step;
        }
    }

    private void unavailable() {
        if (closed) return;
        close();
        listener.onUnavailable();
    }

    @Override public void close() {
        if (closed) return;
        closed = true;
        main.removeCallbacks(timeout);
        if (preview.getSurfaceTextureListener() == this) preview.setSurfaceTextureListener(null);
        if (worker != null && displays != null) displays.unregisterDisplayListener(this);
        if (worker != null) worker.post(this::release);
        else inference.shutdown();
    }

    private void release() {
        // A disconnected camera service can also fail during teardown.
        try { if (session != null) session.close(); } catch (RuntimeException ignored) { }
        try { if (camera != null) camera.close(); } catch (RuntimeException ignored) { }
        session = null;
        camera = null;
        if (reader != null) { reader.close(); reader = null; }
        if (surface != null) { surface.release(); surface = null; }
        inference.shutdown();
        // An in-flight open needs this looper to deliver the device so we can close it.
        if (!opening) capture.quitSafely();
    }
}
