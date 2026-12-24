// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import static android.view.View.GONE;
import static android.view.View.VISIBLE;

import android.Manifest;
import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Outline;
import android.graphics.Paint;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Build;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.TextureView;
import android.view.View;
import android.view.ViewOutlineProvider;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.util.Arrays;

/** An app-window lock only. Device credentials authorize all changes to enrollment. */
public final class FaceUnlockActivity extends Activity {
    private static final String MANAGE = "manage";
    static final String APPROVED_AT = "approved_at";
    private static final int CAMERA = 1, CREDENTIAL = 2;
    private static final int UNLOCK = 1, ENROLL = 2, REMOVE = 3;
    private static final int BG = 0xff0c131d, WHITE = 0xfff3f7fc, MUTED = 0xffb2c0d0, MINT = 0xff82e4cd;
    private static final int MATCH_PARENT = -1, WRAP_CONTENT = -2;

    static Intent verify(Context c) { return new Intent(c, FaceUnlockActivity.class); }
    static Intent manage(Context c) { return verify(c).putExtra(MANAGE, true); }

    private boolean manage, resumed, askingCamera, confirmEnrollment, writing, retry;
    private int pending, approved, notice;
    private long approvedAt;
    private CancellationSignal prompt;
    private KeyguardManager keyguard;
    private Scan scan;
    private TextView title, status, detail, warning;
    private Button primary, secondary;
    private Dial dial;

    @Override protected void attachBaseContext(Context base) {
        super.attachBaseContext(AppLanguage.wrap(base));
    }

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_SECURE);
        manage = getIntent().getBooleanExtra(MANAGE, false);
        keyguard = getSystemService(KeyguardManager.class);
        build();
        idle();
    }

    private boolean foreground() {
        return resumed && hasWindowFocus() && !isFinishing() && !isDestroyed()
                && !isInPictureInPictureMode() && keyguard != null && !keyguard.isDeviceLocked();
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        advance();
    }

    @Override public void onWindowFocusChanged(boolean focused) {
        super.onWindowFocusChanged(focused);
        if (focused) advance();
        else stopScan();
    }

    @Override protected void onPause() {
        resumed = false;
        approved = 0;
        stopScan();
        super.onPause();
    }

    @Override protected void onDestroy() {
        pending = 0;
        if (prompt != null) prompt.cancel();
        stopScan();
        super.onDestroy();
    }

    private boolean permitted() {
        return checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED;
    }

    private boolean secure() {
        return keyguard != null && keyguard.isDeviceSecure();
    }

    // Android may finish its own UI before the app receives focus again. Do not start
    // capture or consume a successful challenge until this window is back in front.
    private void advance() {
        if (!foreground() || writing || scan != null || askingCamera || pending != 0) return;
        if (confirmEnrollment) {
            confirmEnrollment = false;
            challenge(ENROLL);
            return;
        }
        if (approved != 0) {
            int action = approved;
            approved = 0;
            if (!secure() || SystemClock.elapsedRealtime() - approvedAt > 5000) {
                notice = R.string.face_canceled;
            } else if (action == UNLOCK && !manage) {
                unlock();
                return;
            } else if (action == REMOVE && manage) {
                write(null);
                return;
            } else if (action == ENROLL && manage && !FaceVault.enabled(this)) {
                if (permitted()) startScan();
                else { notice = R.string.face_camera_denied; idle(); }
                return;
            }
        }
        if (!manage && !retry && permitted() && FaceExtractor.available() && FaceVault.enabled(this)) startScan();
        else idle();
    }

    private void enroll() {
        if (!foreground() || !manage || !secure() || FaceVault.enabled(this) || askingCamera || writing) return;
        if (permitted()) {
            challenge(ENROLL);
            return;
        }
        // The user chose enrollment after reading the notice. Verification never asks.
        askingCamera = true;
        try {
            requestPermissions(new String[]{Manifest.permission.CAMERA}, CAMERA);
        } catch (RuntimeException denied) {
            askingCamera = false;
            notice = R.string.face_camera_denied;
            idle();
        }
    }

    @Override public void onRequestPermissionsResult(int code, String[] permissions, int[] grants) {
        super.onRequestPermissionsResult(code, permissions, grants);
        if (code != CAMERA || !askingCamera) return;
        askingCamera = false;
        confirmEnrollment = grants.length == 1 && grants[0] == PackageManager.PERMISSION_GRANTED && permitted();
        if (!confirmEnrollment) notice = R.string.face_camera_denied;
        advance();
    }

    @SuppressWarnings("deprecation")
    private void challenge(int operation) {
        if (!foreground() || pending != 0 || writing || askingCamera) return;
        stopScan();
        retry = true;
        if (!secure()) { notice = R.string.face_lock_needed; idle(); return; }
        pending = operation;
        String message = getString(operation == UNLOCK ? R.string.face_verify
                : operation == ENROLL ? R.string.face_confirm_enroll : R.string.face_confirm_clear);
        try {
            if (Build.VERSION.SDK_INT >= 30) {
                prompt = new CancellationSignal();
                new BiometricPrompt.Builder(this).setTitle(message)
                        .setAllowedAuthenticators(BiometricManager.Authenticators.DEVICE_CREDENTIAL)
                        .build().authenticate(prompt, getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
                            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult result) {
                                credential(result.getAuthenticationType()
                                        == BiometricPrompt.AUTHENTICATION_RESULT_TYPE_DEVICE_CREDENTIAL);
                            }
                            @Override public void onAuthenticationError(int code, CharSequence error) {
                                credential(false);
                            }
                        });
            } else {
                Intent intent = keyguard.createConfirmDeviceCredentialIntent(message, null);
                if (intent != null) startActivityForResult(intent, CREDENTIAL);
                else credential(false);
            }
        } catch (RuntimeException unavailable) {
            credential(false);
        }
    }

    @Override protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (Build.VERSION.SDK_INT < 30 && code == CREDENTIAL) credential(result == RESULT_OK);
    }

    private void credential(boolean success) {
        if (pending == 0 || isFinishing() || isDestroyed()) return;
        if (success) {
            approved = pending;
            approvedAt = SystemClock.elapsedRealtime();
        } else notice = R.string.face_canceled;
        prompt = null;
        pending = 0;
        advance();
    }

    private void unlock() {
        if (manage || !foreground()) return;
        stopScan();
        setResult(RESULT_OK, new Intent().putExtra(APPROVED_AT, SystemClock.elapsedRealtime()));
        finish();
    }

    private void startScan() {
        notice = 0;
        title.setText(manage ? R.string.face_enroll : R.string.face_verify);
        detail.setText(R.string.face_hint);
        warning.setVisibility(GONE);
        status.setText(R.string.face_align);
        dial.showCamera(true);
        primary.setVisibility(manage ? GONE : VISIBLE);
        primary.setEnabled(secure());
        primary.setAlpha(primary.isEnabled() ? 1 : 0.45f);
        primary.setText(R.string.face_device_lock);
        primary.setOnClickListener(v -> challenge(UNLOCK));
        secondary.setText(android.R.string.cancel);
        secondary.setOnClickListener(v -> finish());
        scan = new Scan();
        scan.camera.start();
    }

    private void stopScan() {
        Scan old = scan;
        if (old == null) return;
        scan = null;
        old.stop();
        dial.showCamera(false);
    }

    private void failed(Scan source) {
        if (scan != source) return;
        stopScan();
        retry = true;
        notice = R.string.face_unavailable;
        idle();
    }

    private static void erase(float[][] rows) {
        if (rows == null) return;
        for (float[] row : rows) if (row != null) Arrays.fill(row, 0);
        Arrays.fill(rows, null);
    }

    // Inference and Keystore reads never hold the monitor used by stop(). A late callback
    // from an old session can only wipe its own data, never authorize the replacement.
    private final class Scan implements FaceCamera.Listener {
        final FaceCamera camera = new FaceCamera(FaceUnlockActivity.this, dial.preview, this);
        private float[][] samples = manage ? new float[3][] : null;
        private int count;
        private volatile boolean stopped, done;

        @Override public void onUnavailable() { failed(this); }

        @Override public void onFrame(byte[] nv21, int w, int h, int clockwise) {
            if (stopped || done) return;
            float[] next = null;
            try {
                if (!manage && samples == null) {
                    float[][] saved = FaceVault.load(getApplicationContext());
                    synchronized (this) {
                        if (stopped) { erase(saved); return; }
                        samples = saved;
                    }
                }
                FaceExtractor engine = FaceExtractor.get(getApplicationContext());
                if (stopped) return;
                next = engine.extract(nv21, w, h, clockwise);
                synchronized (this) {
                    if (stopped) return;
                    int message = R.string.face_align;
                    if (next == null) {
                        count = 0;
                        if (manage) erase(samples);
                    } else if (manage) {
                        if (FaceMatch.consistent(samples, count, next)) {
                            samples[count++] = next.clone();
                        } else {
                            count = 0;
                            erase(samples);
                            message = R.string.face_single;
                        }
                    } else if (FaceMatch.matches(samples, next)) {
                        count++;
                    } else {
                        count = 0;
                        message = R.string.face_mismatch;
                    }
                    int current = count, text = message;
                    done = current == (manage ? 3 : 2);
                    runOnUiThread(() -> progress(current, text));
                }
            } catch (Exception | LinkageError unavailable) {
                runOnUiThread(() -> failed(this));
            } finally {
                if (next != null) Arrays.fill(next, 0);
            }
        }

        private void progress(int current, int text) {
            if (scan != this || !foreground()) return;
            int required = manage ? 3 : 2;
            dial.progress((float) current / required);
            if (current < required) {
                status.setText(current == 0 ? getString(text) : getString(R.string.face_progress, current, required));
            } else if (!manage) {
                unlock();
            } else {
                float[][] complete;
                synchronized (this) {
                    complete = samples;
                    samples = null;
                }
                stopScan();
                write(complete);
            }
        }

        synchronized void stop() {
            stopped = true;
            camera.close();
            erase(samples);
            samples = null;
        }
    }

    /** Null means removal, which must work without the camera, model or an intact record. */
    private void write(float[][] templates) {
        if (!manage || !foreground() || !secure() || writing) {
            erase(templates);
            idle();
            return;
        }
        writing = true;
        status.setText(templates == null ? R.string.face_removing : R.string.face_saving);
        primary.setEnabled(false);
        secondary.setEnabled(false);
        Context app = getApplicationContext();
        new Thread(() -> {
            int message = templates == null ? R.string.face_cleared : R.string.face_enrolled;
            try {
                synchronized (FaceVault.class) {
                    if (templates == null) FaceVault.clear(app);
                    else if (!FaceVault.enabled(app)) FaceVault.save(app, templates);
                    else message = R.string.face_storage_error;
                }
            } catch (Exception failure) {
                message = R.string.face_storage_error;
            } finally {
                erase(templates);
            }
            int result = message;
            runOnUiThread(() -> {
                if (result == R.string.face_enrolled) MainActivity.faceEnrollmentChanged();
                if (isFinishing() || isDestroyed()) return;
                writing = false;
                notice = result;
                advance();
            });
        }, "face-storage").start();
    }

    private void idle() {
        boolean saved = FaceVault.enabled(this);
        boolean canConfirm = secure();
        boolean available = FaceExtractor.available();
        title.setText(manage ? R.string.face_title : R.string.face_verify);
        dial.progress(manage && saved ? 1 : 0);
        if (notice != 0) status.setText(notice);
        else if (!canConfirm) status.setText(manage ? R.string.face_lock_needed : R.string.face_unavailable);
        else if (manage && saved) status.setText(R.string.face_replace);
        else if (!available) status.setText(R.string.face_unavailable);
        else if (!manage && !permitted()) status.setText(R.string.face_camera_denied);
        else status.setText(manage ? R.string.face_enroll : R.string.face_align);
        detail.setText(manage ? R.string.face_privacy : canConfirm ? R.string.face_fallback : R.string.face_lock_needed);
        warning.setVisibility(manage ? VISIBLE : GONE);
        primary.setVisibility(VISIBLE);
        primary.setEnabled(canConfirm && (!manage || saved || available));
        primary.setAlpha(primary.isEnabled() ? 1 : 0.45f);
        primary.setText(!manage ? R.string.face_device_lock : saved ? R.string.face_clear : R.string.face_start);
        primary.setOnClickListener(v -> {
            if (!manage) challenge(UNLOCK);
            else if (saved) challenge(REMOVE);
            else enroll();
        });
        boolean tryAgain = !manage && available && saved && permitted();
        secondary.setEnabled(true);
        secondary.setText(tryAgain ? R.string.face_camera_retry : manage ? R.string.back : android.R.string.cancel);
        secondary.setOnClickListener(v -> {
            if (!tryAgain) finish();
            else { retry = false; notice = 0; advance(); }
        });
    }

    private int dp(float v) { return Math.round(v * getResources().getDisplayMetrics().density); }

    @SuppressWarnings("deprecation")
    private void build() {
        getWindow().setStatusBarColor(BG);
        getWindow().setNavigationBarColor(BG);
        getWindow().getDecorView().setSystemUiVisibility(View.SYSTEM_UI_FLAG_LAYOUT_STABLE);
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setBackground(new GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM,
                new int[]{0xff142331, BG, 0xff090f17}));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            v.setPadding(insets.getSystemWindowInsetLeft(), insets.getSystemWindowInsetTop(),
                    insets.getSystemWindowInsetRight(), insets.getSystemWindowInsetBottom());
            return insets;
        });
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER);
        body.setPadding(dp(26), dp(24), dp(26), dp(20));
        scroll.addView(body, MATCH_PARENT, WRAP_CONTENT);
        TextView brand = label(body, 14, MINT, 0);
        brand.setLetterSpacing(0.08f);
        brand.setText(getApplicationInfo().loadLabel(getPackageManager()));
        title = label(body, 29, WHITE, 8);
        title.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
        dial = new Dial();
        add(body, dial, 26);
        status = label(body, 18, WHITE, 23);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        detail = label(body, 15, MUTED, 10);
        warning = label(body, 14, 0xffffc990, 8);
        warning.setText(R.string.face_warning);
        primary = button(body, true);
        secondary = button(body, false);
        setContentView(scroll);
    }

    private void add(LinearLayout body, View child, int gap) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT);
        params.topMargin = dp(gap);
        body.addView(child, params);
    }

    private TextView label(LinearLayout body, float sp, int color, int gap) {
        TextView text = new TextView(this);
        text.setTextSize(sp);
        text.setTextColor(color);
        text.setLineSpacing(dp(2), 1);
        text.setGravity(Gravity.CENTER);
        add(body, text, gap);
        return text;
    }

    private Button button(LinearLayout body, boolean filled) {
        Button button = new Button(this);
        button.setFilterTouchesWhenObscured(true);
        button.setAllCaps(false);
        button.setStateListAnimator(null);
        button.setTextSize(16);
        button.setTextColor(filled ? BG : MINT);
        button.setMinHeight(dp(52));
        button.setPadding(dp(16), dp(12), dp(16), dp(12));
        GradientDrawable shape = new GradientDrawable();
        shape.setColor(filled ? MINT : 0x08ffffff);
        shape.setCornerRadius(dp(17));
        button.setBackground(new RippleDrawable(ColorStateList.valueOf(0x33000000), shape, null));
        add(body, button, filled ? 28 : 10);
        return button;
    }

    /** Clip the live preview separately from its progress arc. No captured image is retained. */
    private final class Dial extends FrameLayout {
        private final FrameLayout circle;
        private TextureView preview;
        private final Paint pen = new Paint(Paint.ANTI_ALIAS_FLAG);
        private float fraction;

        Dial() {
            super(FaceUnlockActivity.this);
            setImportantForAccessibility(IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS);
            circle = new FrameLayout(getContext());
            circle.setOutlineProvider(new ViewOutlineProvider() {
                @Override public void getOutline(View view, Outline outline) {
                    outline.setOval(0, 0, view.getWidth(), view.getHeight());
                }
            });
            circle.setClipToOutline(true);
            circle.setBackgroundColor(0xff1b2e3b);
            LayoutParams inset = new LayoutParams(MATCH_PARENT, MATCH_PARENT);
            int gap = dp(11);
            inset.setMargins(gap, gap, gap, gap);
            addView(circle, inset);
            pen.setStyle(Paint.Style.STROKE);
            pen.setStrokeCap(Paint.Cap.ROUND);
        }

        @Override protected void onMeasure(int widthSpec, int heightSpec) {
            int size = Math.min(MeasureSpec.getSize(widthSpec), Math.min(dp(268),
                    Math.max(dp(152), getResources().getDisplayMetrics().heightPixels / 3)));
            int square = MeasureSpec.makeMeasureSpec(size, MeasureSpec.EXACTLY);
            super.onMeasure(square, square);
        }

        void showCamera(boolean show) {
            // Detach the old surface on pause. A later session must not show its last frame.
            if (show) {
                preview = new TextureView(getContext());
                circle.addView(preview, MATCH_PARENT, MATCH_PARENT);
            } else {
                circle.removeAllViews();
                preview = null;
            }
            progress(0);
        }

        void progress(float value) {
            fraction = value;
            invalidate();
        }

        @Override protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            float mid = getWidth() / 2f, r = mid - dp(4);
            pen.setStrokeWidth(dp(4));
            pen.setColor(0xff324958);
            canvas.drawCircle(mid, mid, r, pen);
            pen.setColor(MINT);
            if (fraction > 0) canvas.drawArc(mid - r, mid - r, mid + r, mid + r, -90, 360 * fraction, false, pen);
            if (preview == null) {
                pen.setStrokeWidth(dp(3));
                canvas.drawCircle(mid, 0.82f * mid, 0.21f * r, pen);
                canvas.drawArc(mid - 0.43f * r, mid + 0.14f * r, mid + 0.43f * r,
                        mid + 0.77f * r, 195, 150, false, pen);
            }
        }
    }
}
