// SPDX-License-Identifier: GPL-3.0-or-later

package dev.idroid.panel;

import android.content.Context;
import android.security.keystore.KeyGenParameterSpec;
import android.security.keystore.KeyProperties;

import java.io.DataInputStream;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.FloatBuffer;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.security.GeneralSecurityException;
import java.security.Key;
import java.security.KeyStore;
import java.util.Arrays;

import javax.crypto.Cipher;
import javax.crypto.KeyGenerator;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;

/** Local SFace enrollment. The caller authenticates changes with the device credential. */
final class FaceVault {
    private static final int COUNT = 3, DIMENSIONS = 128;
    private static final int PAYLOAD_BYTES = COUNT * DIMENSIONS * Float.BYTES;
    private static final int IV_BYTES = 12, TAG_BYTES = 16;
    private static final int RECORD_BYTES = IV_BYTES + PAYLOAD_BYTES + TAG_BYTES;
    private static final String STORE = "AndroidKeyStore";
    private static final String RECORD = "templates.bin", TEMP = "templates.tmp";

    private FaceVault() {}

    private static Path directory(Context c) throws IOException {
        File root = c.getNoBackupFilesDir();
        if (root == null || !root.isDirectory()) throw new IOException("Storage unavailable");
        return root.toPath().resolve("face-lock");
    }

    // The directory is the enrollment marker. A corrupt or missing record, lost
    // key or unreadable storage must still require device credential recovery.
    static synchronized boolean enabled(Context c) {
        try {
            return !Files.notExists(directory(c), LinkOption.NOFOLLOW_LINKS);
        } catch (IOException | RuntimeException e) {
            return true;
        }
    }

    private static String alias(Context c) {
        return c.getPackageName() + ".face.sface.v1";
    }

    private static KeyStore store() throws GeneralSecurityException, IOException {
        KeyStore store = KeyStore.getInstance(STORE);
        store.load(null);
        return store;
    }

    private static SecretKey key(String alias, boolean create)
            throws GeneralSecurityException, IOException {
        Key existing = store().getKey(alias, null);
        if (existing instanceof SecretKey) return (SecretKey) existing;
        if (existing != null || !create) throw new GeneralSecurityException("Face key unavailable");
        KeyGenerator generator = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, STORE);
        generator.init(new KeyGenParameterSpec.Builder(alias,
                KeyProperties.PURPOSE_ENCRYPT | KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256)
                .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true)
                .build());
        return generator.generateKey();
    }

    private static void validate(byte[] payload) throws IOException {
        if (payload.length != PAYLOAD_BYTES) throw new IOException("Invalid face record");
        FloatBuffer values = ByteBuffer.wrap(payload).asFloatBuffer();
        for (int i = 0; i < COUNT; i++) {
            double squared = 0;
            for (int j = 0; j < DIMENSIONS; j++) {
                float value = values.get();
                if (!Float.isFinite(value)) throw new IOException("Invalid face template");
                squared += (double) value * value;
            }
            if (Math.abs(Math.sqrt(squared) - 1) > 0.001) {
                throw new IOException("Unnormalized face template");
            }
        }
    }

    static synchronized void save(Context c, float[][] templates)
            throws IOException, GeneralSecurityException {
        if (templates == null || templates.length != COUNT) throw new IOException("Invalid face set");
        Path dir = directory(c);
        boolean fresh = Files.notExists(dir, LinkOption.NOFOLLOW_LINKS);
        if (!fresh && !Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Face storage unavailable");
        }
        byte[] payload = new byte[PAYLOAD_BYTES];
        ByteBuffer record = ByteBuffer.allocate(RECORD_BYTES);
        try {
            FloatBuffer values = ByteBuffer.wrap(payload).asFloatBuffer();
            for (float[] row : templates) {
                if (row == null || row.length != DIMENSIONS) throw new IOException("Invalid face set");
                values.put(row);
            }
            validate(payload);
            String alias = alias(c);
            Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
            cipher.init(Cipher.ENCRYPT_MODE, key(alias, fresh)); // Keystore generates a fresh IV.
            cipher.updateAAD(alias.getBytes(StandardCharsets.UTF_8));
            byte[] iv = cipher.getIV();
            byte[] encrypted = cipher.doFinal(payload);
            if (iv == null || iv.length != IV_BYTES || encrypted.length != PAYLOAD_BYTES + TAG_BYTES) {
                throw new GeneralSecurityException("Unexpected GCM parameters");
            }
            record.put(iv).put(encrypted).flip();
        } finally {
            Arrays.fill(payload, (byte) 0);
        }

        if (fresh) Files.createDirectory(dir);
        Path temp = dir.resolve(TEMP);
        Files.deleteIfExists(temp);
        try {
            try (FileChannel out = FileChannel.open(temp, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE)) {
                while (record.hasRemaining()) out.write(record);
                out.force(true);
            }
            Files.move(temp, dir.resolve(RECORD), StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(temp);
        }
    }

    static synchronized float[][] load(Context c) throws IOException, GeneralSecurityException {
        Path dir = directory(c);
        Path file = dir.resolve(RECORD);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)
                || !Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)) {
            throw new IOException("Face record unavailable");
        }
        byte[] record = new byte[RECORD_BYTES];
        try (DataInputStream in = new DataInputStream(Files.newInputStream(file))) {
            in.readFully(record);
            if (in.read() != -1) throw new IOException("Invalid face record");
        }
        String alias = alias(c);
        Cipher cipher = Cipher.getInstance("AES/GCM/NoPadding");
        cipher.init(Cipher.DECRYPT_MODE, key(alias, false),
                new GCMParameterSpec(TAG_BYTES * 8, record, 0, IV_BYTES));
        cipher.updateAAD(alias.getBytes(StandardCharsets.UTF_8));
        byte[] payload = cipher.doFinal(record, IV_BYTES, RECORD_BYTES - IV_BYTES);
        try {
            validate(payload);
            FloatBuffer values = ByteBuffer.wrap(payload).asFloatBuffer();
            float[][] templates = new float[COUNT][DIMENSIONS];
            for (float[] row : templates) values.get(row);
            return templates;
        } finally {
            Arrays.fill(payload, (byte) 0);
        }
    }

    static synchronized void clear(Context c) throws IOException, GeneralSecurityException {
        Path dir = directory(c);
        store().deleteEntry(alias(c));
        if (Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) {
            Files.deleteIfExists(dir.resolve(TEMP));
            Files.deleteIfExists(dir.resolve(RECORD));
        }
        Files.deleteIfExists(dir);
    }
}
