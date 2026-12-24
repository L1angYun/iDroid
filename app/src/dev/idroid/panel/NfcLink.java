// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import android.app.KeyguardManager;
import android.content.DialogInterface;
import android.net.LocalServerSocket;
import android.net.LocalSocket;
import android.net.LocalSocketAddress;
import android.nfc.NdefMessage;
import android.nfc.NfcAdapter;
import android.nfc.Tag;
import android.nfc.tech.Ndef;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.system.ErrnoException;
import android.system.Os;
import android.system.OsConstants;
import android.system.StructPollfd;
import android.system.StructStat;
import android.util.Log;
import android.view.View;
import android.view.WindowManager;
import android.widget.Button;

import java.io.DataInputStream;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.io.OutputStream;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import static dev.idroid.panel.NfcProtocol.*;

/** One approved, foreground NDEF reader. Never retain tags, pass UIDs or dispatch URLs. */
final class NfcLink {
    private static final int FLAGS = NfcAdapter.FLAG_READER_NFC_A | NfcAdapter.FLAG_READER_NFC_B
            | NfcAdapter.FLAG_READER_NFC_F | NfcAdapter.FLAG_READER_NFC_V;
    private final MainActivity activity;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private final LocalSocket bound = new LocalSocket(LocalSocket.SOCKET_STREAM);
    private final LocalServerSocket listener;
    private final AtomicReference<Scan> current = new AtomicReference<>();
    private volatile boolean closed;

    static NfcLink open(MainActivity activity) {
        try {
            return new NfcLink(activity);
        } catch (IOException | ErrnoException | RuntimeException e) {
            Log.w("iDroid", "NFC listener unavailable");
            return null;
        }
    }

    private NfcLink(MainActivity activity) throws IOException, ErrnoException {
        this.activity = activity;
        File path = new File(Device.PHONE.home(activity), "nfc.sock");
        try {
            StructStat st = Os.lstat(path.getPath());
            if (!OsConstants.S_ISSOCK(st.st_mode) || st.st_uid != Process.myUid() || !path.delete())
                throw new IOException("NFC socket in use");
        } catch (ErrnoException e) {
            if (e.errno != OsConstants.ENOENT) throw e;
        }
        try {
            bound.bind(new LocalSocketAddress(path.getPath(), LocalSocketAddress.Namespace.FILESYSTEM));
            listener = new LocalServerSocket(bound.getFileDescriptor());
        } catch (IOException | RuntimeException e) {
            bound.close();
            throw e;
        }
        new Thread(this::serve, "NFC requests").start();
    }

    void cancel() {
        Scan scan = current.get();
        if (scan != null) scan.finish(CANCELLED);
    }

    void close() {
        closed = true;
        cancel();
        // Wake accept. Only the listener thread closes the descriptor.
        FileDescriptor fd = bound.getFileDescriptor();
        if (fd == null) return;
        try { Os.shutdown(fd, OsConstants.SHUT_RDWR); }
        catch (ErrnoException ignored) { }
    }

    private NfcAdapter enabled() {
        try {
            NfcAdapter adapter = NfcAdapter.getDefaultAdapter(activity);
            if (adapter == null || !adapter.isEnabled()) return null;
            if (Build.VERSION.SDK_INT >= 35 && adapter.isReaderOptionSupported()
                    && !adapter.isReaderOptionEnabled()) return null;
            return adapter;
        } catch (RuntimeException ignored) { }  // NFC service restarting or unavailable.
        return null;
    }

    private void serve() {
        try {
            while (!closed) {
                LocalSocket peer = listener.accept();
                boolean transferred = false;
                try {
                    if (closed || peer.getPeerCredentials().getUid() != Process.myUid()) continue;
                    peer.setSoTimeout(1000);
                    DataInputStream in = new DataInputStream(new LocalSocketInput(peer.getInputStream()));
                    NfcProtocol request;
                    try {
                        request = new NfcProtocol(in);
                    } catch (IOException invalid) {
                        peer.getOutputStream().write(status(UNAVAILABLE));
                        continue;
                    }
                    // Probes must complete while a reader or its prompt is already open.
                    if (request.op == PROBE) {
                        peer.getOutputStream().write(status(enabled() == null ? UNAVAILABLE : READY));
                        continue;
                    }
                    Scan scan = new Scan(request.identifier);
                    if (!claim(scan)) {
                        peer.getOutputStream().write(status(BUSY));
                        continue;
                    }
                    new Thread(() -> scan.serve(peer), "NFC session").start();
                    transferred = true;
                } catch (IOException ignored) {
                    // The guest can close at any point, including while opening the device.
                } finally {
                    if (!transferred) try { peer.close(); } catch (IOException ignored) { }
                }
            }
        } catch (IOException e) {
            if (!closed) Log.w("iDroid", "NFC listener stopped");
        } finally {
            try { bound.close(); } catch (IOException ignored) { }
        }
    }

    // A guest can immediately reopen from its invalidation callback, before the
    // old socket's hangup reaches the UI. Wait only on this listener thread.
    private boolean claim(Scan next) {
        Scan previous = current.get();
        if (previous != null) {
            try {
                previous.released.await(100, TimeUnit.MILLISECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return !closed && current.compareAndSet(null, next);
    }

    private final class Scan {
        private final String identifier;
        private final Replies replies = new Replies();
        private final CountDownLatch released = new CountDownLatch(1);
        private final long focusDeadline = SystemClock.elapsedRealtime() + 350;
        private final Runnable check = this::check;
        // Prompt, reader ownership and timers belong to the UI thread.
        private Dialogs.Modal dialog;
        private NfcAdapter reader;
        private long expires;
        private int count;

        Scan(String identifier) { this.identifier = identifier; }

        void serve(LocalSocket peer) {
            try (LocalSocket socket = peer) {
                OutputStream out = socket.getOutputStream();
                StructPollfd fd = new StructPollfd();
                fd.fd = socket.getFileDescriptor();
                fd.events = (short) OsConstants.POLLIN;
                StructPollfd[] poll = {fd};
                ui.post(this::confirm);
                for (;;) {
                    // The guest reads only. Readability or a hangup ends this session
                    // even if the guest disappears with the approval prompt open.
                    if (Os.poll(poll, 50) != 0) break;
                    byte[] frame = replies.poll();
                    if (frame == null) continue;
                    out.write(frame);
                    if (frame[0] < 0) break;  // Signed, big-endian terminal status.
                }
            } catch (IOException | ErrnoException ignored) {
                // Guest disconnected or stopped reading.
            } finally {
                ui.post(() -> finish(CANCELLED));
            }
        }

        private boolean foreground() {
            if (closed || !activity.nfcForeground()) return false;
            KeyguardManager lock = activity.getSystemService(KeyguardManager.class);
            PowerManager power = activity.getSystemService(PowerManager.class);
            return lock != null && !lock.isKeyguardLocked() && power != null && power.isInteractive();
        }

        private void confirm() {
            if (current.get() != this) return;
            if (!foreground()) { finish(CANCELLED); return; }
            // Dismissing the previous dialog restores activity focus asynchronously.
            if (!activity.hasWindowFocus()) {
                if (SystemClock.elapsedRealtime() < focusDeadline) ui.postDelayed(this::confirm, 16);
                else finish(CANCELLED);
                return;
            }
            if (enabled() == null) { finish(UNAVAILABLE); return; }
            expires = SystemClock.elapsedRealtime() + 30000;
            dialog = Dialogs.builder(activity).setTitle(R.string.nfc_title)
                    .setMessage(activity.getString(R.string.nfc_request, identifier))
                    .setNegativeButton(android.R.string.cancel, (d, i) -> finish(CANCELLED))
                    .setPositiveButton(R.string.nfc_allow, null).create();
            dialog.setOnDismissListener(d -> finish(CANCELLED));
            // Keep this same window in front throughout the scan. Showing it takes
            // focus from the activity. Losing the dialog's own focus cancels instead.
            Button allow = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
            allow.setFilterTouchesWhenObscured(true);
            allow.setOnClickListener(this::approve);
            dialog.getWindow().getDecorView().getViewTreeObserver()
                    .addOnWindowFocusChangeListener(focused -> { if (!focused) finish(CANCELLED); });
            try { dialog.show(); }
            catch (WindowManager.BadTokenException e) { finish(CANCELLED); return; }
            ui.postDelayed(check, 1000);
        }

        private boolean ready() {
            if (current.get() != this) return false;
            if (!foreground() || !dialog.isShowing() || !dialog.getWindow().getDecorView().hasWindowFocus())
                finish(CANCELLED);
            else if (SystemClock.elapsedRealtime() >= expires) finish(TIMEOUT);
            else return true;
            return false;
        }

        private void check() {
            if (!ready()) return;
            if (enabled() == null) { finish(UNAVAILABLE); return; }
            ui.postDelayed(check, Math.min(1000, expires - SystemClock.elapsedRealtime()));
        }

        private void approve(View allow) {
            if (!ready() || reader != null) return;
            reader = enabled();
            if (reader == null) { finish(UNAVAILABLE); return; }
            try {
                // Keep Android's native NDEF check. Reader mode temporarily suspends
                // card emulation, so only enable it after this session's approval.
                reader.enableReaderMode(activity, this::discovered, FLAGS, null);
            } catch (RuntimeException e) {
                finish(UNAVAILABLE);
                return;
            }
            expires = SystemClock.elapsedRealtime() + 60000;
            allow.setVisibility(View.GONE);
            dialog.getButton(DialogInterface.BUTTON_NEGATIVE).setText(R.string.nfc_stop);
            dialog.setMessage(activity.getString(R.string.nfc_hold, identifier));
            dialog.setTitle(activity.getText(R.string.nfc_reading));
            replies.start();
        }

        private void discovered(Tag tag) {
            if (current.get() != this) return;
            Ndef ndef = Ndef.get(tag);
            NdefMessage message = ndef == null ? null : ndef.getCachedNdefMessage();
            if (message == null || message.getByteArrayLength() > MAX_NDEF) return;
            byte[] bytes = message.toByteArray();
            ui.post(() -> {
                if (!ready() || reader == null) return;
                if (enabled() == null || !replies.tag(bytes)) { finish(UNAVAILABLE); return; }
                dialog.setMessage(activity.getString(R.string.nfc_count, ++count, identifier));
            });
        }

        private void finish(int reason) {
            if (!current.compareAndSet(this, null)) return;
            ui.removeCallbacks(check);
            replies.end(reason);
            if (reader != null) {
                try { reader.disableReaderMode(activity); } catch (RuntimeException ignored) { }
                reader = null;
            }
            if (dialog != null) dialog.dismiss();
            released.countDown();
        }
    }
}
