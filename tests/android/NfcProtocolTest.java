// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;

import static dev.idroid.panel.NfcProtocol.*;

/** Run with javac --release 8 on a host, without Android or tag hardware. */
public final class NfcProtocolTest {
    private static byte[] request(int operation, String id) {
        byte[] bytes = id.getBytes(StandardCharsets.UTF_8);
        return ByteBuffer.allocate(bytes.length + 2).put((byte) operation).put((byte) bytes.length)
                .put(bytes).array();
    }

    private static NfcProtocol parse(byte[] bytes) throws IOException {
        return new NfcProtocol(new DataInputStream(new ByteArrayInputStream(bytes)));
    }

    private static void reject(byte[] bytes) {
        try {
            parse(bytes);
            throw new AssertionError("Accepted malformed NFC request");
        } catch (IOException expected) { }
    }

    private static void expect(boolean result, String what) {
        if (!result) throw new AssertionError(what);
    }

    private static void frame(byte[] bytes, int code) {
        expect(bytes != null && bytes.length == 4 && ByteBuffer.wrap(bytes).getInt() == code,
                "Missing or incorrect NFC status " + code);
    }

    public static void main(String[] args) throws IOException {
        String id = "TEAM.dev.idroid.test-1_x";
        NfcProtocol probe = parse(request(1, id));
        expect(probe.op == PROBE && id.equals(probe.identifier), "probe request");
        char[] max = new char[255];
        Arrays.fill(max, 'a');
        NfcProtocol scan = parse(request(2, new String(max)));
        expect(scan.op == SCAN && scan.identifier.equals(new String(max)), "unsigned caller length");
        reject(request(0, id));
        reject(request(3, id));
        reject(request(2, ""));
        reject(request(2, "fake\napp"));
        reject(request(2, "fake\u202eapp"));
        reject(new byte[] {2, 1, (byte) 255});
        reject(new byte[] {1, 2, 'a'});
        frame(status(READY), 0);
        frame(status(UNAVAILABLE), -1);
        frame(status(CANCELLED), -2);
        frame(status(TIMEOUT), -3);
        frame(status(BUSY), -4);

        // A well-known URI record, followed by a full-size message frame.
        byte[] uri = {(byte) 0xd1, 1, 2, 'U', 4, 'x'};
        Replies replies = new Replies();
        expect(!replies.tag(uri) && replies.poll() == null, "no tag before approval");
        replies.start();
        replies.start();
        expect(!replies.tag(null) && !replies.tag(new byte[0]) && !replies.tag(new byte[65537]),
                "invalid NDEF size");
        expect(replies.tag(uri) && replies.tag(new byte[65536]), "repeated scans");
        frame(replies.poll(), 0);
        byte[] payload = replies.poll();
        expect(ByteBuffer.wrap(payload).getInt() == uri.length &&
                Arrays.equals(uri, Arrays.copyOfRange(payload, 4, payload.length)), "NDEF data");
        byte[] largest = replies.poll();
        expect(largest.length == 65540 && ByteBuffer.wrap(largest).getInt() == 65536, "maximum size");
        expect(replies.poll() == null, "single activation");

        expect(replies.tag(uri), "queued tag");
        replies.end(CANCELLED);
        replies.end(TIMEOUT);
        replies.start();
        frame(replies.poll(), -2);
        expect(!replies.tag(uri) && replies.poll() == null, "no data after cancellation");
        Replies denied = new Replies();
        denied.end(UNAVAILABLE);
        denied.start();
        frame(denied.poll(), -1);
        expect(denied.poll() == null, "denied before activation");
        Replies stalled = new Replies();
        stalled.start();
        frame(stalled.poll(), 0);
        for (int i = 0; i < 8; i++) expect(stalled.tag(uri), "queue space");
        expect(!stalled.tag(uri), "bounded queue");
        stalled.end(TIMEOUT);
        frame(stalled.poll(), -3);
        expect(stalled.poll() == null, "timeout discards pending data");
        System.out.println("NfcProtocolTest passed");
    }
}
