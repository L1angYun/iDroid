// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.TimeUnit;

/** Native requirements of the arm64e_x1 firmware, separate from the host's basic ARM64 check. */
final class PhoneCpu {
    static final PhoneCpu UNKNOWN = new PhoneCpu(false, null);
    static volatile PhoneCpu last;
    final boolean supported;
    final String missing;

    private PhoneCpu(boolean supported, String missing) {
        this.supported = supported;
        this.missing = missing;
    }

    static PhoneCpu result(int status, String cssc, String pauth) {
        if (status == 0 && "CSSC=supported".equals(cssc) && "PAuth_LR=supported".equals(pauth))
            return new PhoneCpu(true, null);
        if (status != 1) return UNKNOWN;
        boolean c = "CSSC=unsupported".equals(cssc);
        boolean p = "PAuth_LR=unsupported".equals(pauth);
        if (!c && !p) return UNKNOWN;
        return new PhoneCpu(false, c && p ? "CSSC, PAuth_LR" : c ? "CSSC" : "PAuth_LR");
    }

    // Only on a worker thread. Old kernels sometimes omit these features in /proc/cpuinfo.
    static PhoneCpu check(String kernel) {
        Process probe = null;
        try {
            probe = new ProcessBuilder(kernel, "--check-phone-cpu").start();
            if (!probe.waitFor(5, TimeUnit.SECONDS)) return UNKNOWN;
            try (BufferedReader in = new BufferedReader(new InputStreamReader(
                    probe.getInputStream(), StandardCharsets.US_ASCII))) {
                return result(probe.exitValue(), in.readLine(), in.readLine());
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (IOException | RuntimeException ignored) {
            // An unavailable probe is not evidence that an instruction is missing.
        } finally {
            if (probe != null && probe.isAlive()) probe.destroyForcibly();
        }
        return UNKNOWN;
    }
}
