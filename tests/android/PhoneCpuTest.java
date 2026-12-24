// SPDX-License-Identifier: GPL-3.0-or-later
package dev.idroid.panel;

public final class PhoneCpuTest {
    public static void main(String[] args) {
        for (String c : new String[]{"supported", "unsupported", "unknown"}) {
            for (String p : new String[]{"supported", "unsupported", "unknown"}) {
                boolean supported = c.equals("supported") && p.equals("supported");
                boolean missing = c.equals("unsupported") || p.equals("unsupported");
                PhoneCpu result = PhoneCpu.result(supported ? 0 : missing ? 1 : 2,
                        "CSSC=" + c, "PAuth_LR=" + p);
                if (result.supported != supported || (result.missing != null) != missing
                        || missing && (result.missing.contains("CSSC") != c.equals("unsupported")
                            || result.missing.contains("PAuth_LR") != p.equals("unsupported")))
                    throw new AssertionError(c + " " + p);
            }
        }
        if (PhoneCpu.result(1, null, null) != PhoneCpu.UNKNOWN
                || PhoneCpu.result(0, "CSSC=supported", null) != PhoneCpu.UNKNOWN
                || PhoneCpu.result(2, "CSSC=unsupported", "PAuth_LR=unknown") != PhoneCpu.UNKNOWN)
            throw new AssertionError("incomplete or failed probe");
        if (args.length == 1) {
            PhoneCpu actual = PhoneCpu.check(args[0]);
            if (actual == PhoneCpu.UNKNOWN) throw new AssertionError("native probe failed");
            System.out.println("arm64e_x1: " + (actual.supported ? "supported" : "missing " + actual.missing));
        }
        System.out.println("PhoneCpuTest passed");
    }
}
