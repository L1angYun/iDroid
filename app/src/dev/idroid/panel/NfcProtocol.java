// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;

/** /dev/idroid-nfc. The kernel sends the operation and caller ID before returning the fd. */
final class NfcProtocol {
    static final int PROBE = 1, SCAN = 2;
    static final int READY = 0, UNAVAILABLE = -1, CANCELLED = -2, TIMEOUT = -3, BUSY = -4;
    static final int MAX_NDEF = 65536;

    final int op;
    final String identifier;

    NfcProtocol(DataInputStream input) throws IOException {
        op = input.readUnsignedByte();
        if (op != PROBE && op != SCAN) throw new IOException("NFC operation");
        byte[] bytes = new byte[input.readUnsignedByte()];
        input.readFully(bytes);
        identifier = new String(bytes, StandardCharsets.UTF_8);
        // Never display a partial identifier, control characters or direction overrides.
        if (!identifier.matches("[A-Za-z0-9._-]+")) throw new IOException("NFC application identifier");
    }

    static byte[] status(int value) {
        return ByteBuffer.allocate(4).putInt(value).array();
    }

    // UI thread produces complete frames. The socket thread alone writes them.
    // Cancellation drops any queued tag data and ends the sequence exactly once.
    static final class Replies {
        private final ArrayDeque<byte[]> frames = new ArrayDeque<>();
        private boolean active, ended;

        synchronized void start() {
            if (active || ended) return;
            frames.add(status(READY));
            active = true;
        }

        synchronized boolean tag(byte[] data) {
            if (!active || ended || data == null || data.length == 0 || data.length > MAX_NDEF
                    || frames.size() >= 8) return false;
            frames.add(ByteBuffer.allocate(data.length + 4).putInt(data.length).put(data).array());
            return true;
        }

        synchronized void end(int reason) {
            if (ended) return;
            ended = true;
            frames.clear();
            frames.add(status(reason));
        }

        synchronized byte[] poll() { return frames.poll(); }
    }
}
