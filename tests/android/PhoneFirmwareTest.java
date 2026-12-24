// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;

public final class PhoneFirmwareTest {
    private static final String MAX_TREE = "DeviceTree.v64ap.im4p", LEGACY_TREE = "DeviceTree.d27ap.im4p";

    private static void check(Path home, String selected, boolean legacy, String expected) {
        String actual = PhoneFirmware.model(home.toFile(), selected, legacy, MAX_TREE, LEGACY_TREE);
        if (!expected.equals(actual)) throw new AssertionError("expected " + expected + ", got " + actual);
    }

    public static void main(String[] args) throws Exception {
        Path home = Files.createTempDirectory("phone-firmware");
        try {
            check(home, null, false, "iPhone17,1");
            check(home, "iPad14,1", false, "iPhone17,1");
            check(home, null, true, "iPhone14,7");
            check(home, "iPhone19,3", false, "iPhone19,3");
            check(home, "iPhone14,7", false, "iPhone14,7");

            // The older builds fetched a unique device tree before the shared App cryptex.
            Path dir = Files.createDirectories(home.resolve("firmware"));
            Files.createFile(dir.resolve("141-82350-115.dmg"));
            check(home, null, false, "iPhone17,1");
            Path part = Files.write(dir.resolve(MAX_TREE + ".part"), new byte[] {1});
            check(home, null, false, "iPhone19,3");
            Files.move(part, dir.resolve(MAX_TREE));
            check(home, null, false, "iPhone19,3");
            check(home, "iPhone17,1", false, "iPhone17,1");
            Files.delete(dir.resolve(MAX_TREE));
            Files.createFile(dir.resolve(LEGACY_TREE));
            check(home, null, false, "iPhone14,7");
            check(home, "iPhone17,1", true, "iPhone17,1");

            // An installed root wins over a stale picker preference and downloaded members.
            Path cache = Files.createDirectories(home.resolve("root/System/Library/Caches/idroid"));
            Path identity = cache.resolve("identity");
            Files.createFile(Files.createDirectories(home.resolve("root/sbin")).resolve("launchd"));
            check(home, "iPhone19,3", false, "iPhone14,7");
            Files.write(identity, "machine=iPhone17,1\nboard=D93AP\n".getBytes(StandardCharsets.UTF_8));
            check(home, "iPhone19,3", true, "iPhone17,1");
            Files.write(identity, "board=V64AP\nmachine=iPhone19,3\n".getBytes(StandardCharsets.UTF_8));
            check(home, "iPhone17,1", false, "iPhone19,3");
            Files.write(identity, "machine=iPhone19,30\n".getBytes(StandardCharsets.UTF_8));
            check(home, "iPhone19,3", false, "iPhone17,1");
        } finally {
            try (Stream<Path> paths = Files.walk(home)) {
                for (Path file : paths.sorted(Comparator.reverseOrder()).toArray(Path[]::new)) Files.delete(file);
            }
        }
        System.out.println("PhoneFirmwareTest passed");
    }
}
