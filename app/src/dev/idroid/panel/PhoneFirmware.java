// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;

/** One iPhone slot. Its installed identity takes precedence over any setup preference. */
final class PhoneFirmware {
    static final String PRO = "iPhone17,1", PRO_MAX = "iPhone19,3", LEGACY = "iPhone14,7";

    private PhoneFirmware() { }

    static String model(File home, String selected, boolean legacy, String maxTree, String legacyTree) {
        if (new File(home, "root/sbin/launchd").exists()) {
            // Local IPSW installs need not leave a device tree in firmware/.
            File identity = new File(home, "root/System/Library/Caches/idroid/identity");
            if (!identity.isFile()) return LEGACY; // ikernel's built-in iPhone 14
            try (BufferedReader in = Files.newBufferedReader(identity.toPath(), StandardCharsets.UTF_8)) {
                for (String line; (line = in.readLine()) != null; ) {
                    if (!line.startsWith("machine=")) continue;
                    String machine = line.substring("machine=".length());
                    if (PRO_MAX.equals(machine) || LEGACY.equals(machine)) return machine;
                    return PRO;
                }
            } catch (IOException ignored) {
                // Never infer an installed device from a download in another state.
            }
            return PRO;
        }
        if (PRO.equals(selected) || PRO_MAX.equals(selected) || LEGACY.equals(selected)) return selected;
        if (legacy) return LEGACY;
        // Earlier builds did not record the default download. FirmwareDownload fetches
        // the device tree first. The App cryptex is shared between the 16 and 18.
        File dir = new File(home, "firmware");
        if (started(dir, maxTree)) return PRO_MAX;
        if (started(dir, legacyTree)) return LEGACY;
        return PRO;
    }

    private static boolean started(File dir, String tree) {
        return new File(dir, tree).isFile() || new File(dir, tree + ".part").length() > 0;
    }
}
