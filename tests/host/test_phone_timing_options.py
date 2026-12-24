# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the Android GPU boot arguments without an Android SDK or device."""
from pathlib import Path
import re
import shutil
import subprocess
import tempfile
import unittest
import xml.etree.ElementTree as ET

APP = Path(__file__).resolve().parents[2] / "app"


def block(source, signature):
    start = source.index(signature)
    end = source.index("{", start) + 1
    depth = 1
    while depth:
        depth += (source[end] == "{") - (source[end] == "}")
        end += 1
    return source[start:end]


JAVA = """
package android.content;

import java.io.File;
import java.util.*;

class SharedPreferences {
    final Map<String, String> values = new HashMap<>();
    final Map<String, Boolean> flags = new HashMap<>();
    String getString(String key, String fallback) { return values.getOrDefault(key, fallback); }
    boolean getBoolean(String key, boolean fallback) { return flags.getOrDefault(key, fallback); }
    SharedPreferences edit() { return this; }
    SharedPreferences putString(String key, String value) { values.put(key, value); return this; }
    SharedPreferences putBoolean(String key, boolean value) { flags.put(key, value); return this; }
    void apply() {}
}
class Context {
    static final int MODE_PRIVATE = 0;
    final SharedPreferences prefs = new SharedPreferences();
    Gpu.Device phoneProfile = Gpu.Device.PHONE;
    SharedPreferences getSharedPreferences(String name, int mode) {
        if (!"panel".equals(name) || mode != MODE_PRIVATE) throw new AssertionError(name);
        return prefs;
    }
}
public class Gpu {
    static class R { static class string { __RESOURCES__ } }
    enum Device {
        PHONE, LEGACY_PHONE, PHONE_18_PRO_MAX, PAD, WATCH, TV, MAC;
        Device profile(Context c) { return this == PHONE ? c.phoneProfile : this; }
    }
    enum Probe { YES, EXPERIMENTAL, APPS, SERVICES }
    static class Attempt { boolean small; }
    static float screen;
    static float allowedRate(Context c, Device device, boolean small) {
        // Allow a synthetic 120 Hz small GPU to test the exclusion independently of the rate cap.
        return screen;
    }
    static List<String> serviceOptions(File home, String socket, boolean restricted, boolean camera) {
        return new ArrayList<>(Arrays.asList("--gpu", socket));
    }
    static void addRenderingEnvironment(List<String> options, Device device, Attempt attempt) {}

    __SOURCE__

    static void check(Context c, Device device, Probe probe, boolean small,
                      float rate, int expectedHz, String... flags) {
        screen = rate;
        Attempt a = new Attempt();
        a.small = small;
        List<String> actual = options(c, null, "socket", device, a, probe, false);
        List<String> expected = new ArrayList<>(Arrays.asList("--gpu", "socket"));
        if (expectedHz > 0) Collections.addAll(expected, "--refresh", String.valueOf(expectedHz));
        Collections.addAll(expected, flags);
        if (!actual.equals(expected)) throw new AssertionError(device + "/" + c.phoneProfile
                + " " + probe + " small=" + small + ": " + actual + " != " + expected);
    }

    public static void main(String[] args) {
        Context c = new Context();
        Device phone = Device.PHONE;
        Probe gpu = Probe.YES;
        String paired = "--phone-paired-clock";
        if (DEFAULT_PAIRED_CLOCK || !"paired_clock".equals(PAIRED_CLOCK)) throw new AssertionError();
        check(c, phone, gpu, false, 120, 120);
        c.prefs.edit().putBoolean(PAIRED_CLOCK, true).apply();
        check(c, phone, gpu, false, 120, 120, paired);
        check(c, phone, gpu, false, 119.88f, 120, paired);
        check(c, phone, Probe.EXPERIMENTAL, false, 120, 120, paired);
        check(c, phone, Probe.APPS, false, 120, 120);
        check(c, phone, Probe.SERVICES, false, 120, 120);
        for (Device d : Device.values()) if (d != phone) check(c, d, gpu, false, 120, 120);
        // The same phone slot can hold a different installed firmware.
        c.phoneProfile = Device.LEGACY_PHONE;
        check(c, phone, gpu, false, 120, 120);
        c.phoneProfile = Device.PHONE_18_PRO_MAX;
        check(c, phone, gpu, false, 120, 120);
        c.phoneProfile = phone;
        check(c, phone, gpu, true, 120, 120);
        check(c, phone, gpu, false, 0, 0);
        check(c, phone, gpu, false, 60.1f, 60);
        check(c, phone, gpu, false, 90, 90);
        check(c, phone, gpu, false, 144, 144);
        RefreshMode.HZ60.save(c);
        check(c, phone, gpu, false, 120, 60);
        RefreshMode.HZ30.save(c);
        check(c, phone, gpu, false, 90, 30);
        RefreshMode.AUTO.save(c);
        check(c, phone, gpu, false, 120, 120, paired);
        c.prefs.edit().putBoolean(PAIRED_CLOCK, false).apply();
        check(c, phone, gpu, false, 120, 120);
    }
}
"""


class PhoneTimingOptionsTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_gpu_options(self):
        source = (APP / "src/dev/idroid/panel/Gpu.java").read_text(encoding="utf-8")
        default = re.search(r"static final boolean DEFAULT_PAIRED_CLOCK = [^;]+;", source)
        preference = re.search(r"static final String PAIRED_CLOCK = [^;]+;", source)
        self.assertIsNotNone(default)
        self.assertIsNotNone(preference)
        code = "\n".join([default.group(), preference.group(),
                          block(source, "enum RefreshMode "),
                          block(source, "private static List<String> options(")])
        keys = set(re.findall(r"R\.string\.(\w+)", code))
        keys.update(("settings_phone_timing", "settings_phone_timing_help"))
        for locale in ("values", "values-zh"):
            resources = ET.parse(APP / "res" / locale / "strings.xml")
            self.assertFalse(keys - {s.get("name") for s in resources.findall("string") if s.text})
        labels = "\n".join(f"static final int {key} = {i};" for i, key in enumerate(sorted(keys)))
        with tempfile.TemporaryDirectory() as tmp:
            path = Path(tmp) / "Gpu.java"
            path.write_text(JAVA.replace("__SOURCE__", code).replace("__RESOURCES__", labels),
                            encoding="utf-8")
            subprocess.run(["javac", "--release", "8", "-encoding", "UTF-8", "-d", tmp, str(path)],
                           check=True, timeout=30)
            subprocess.run(["java", "-cp", tmp, "android.content.Gpu"], check=True, timeout=30)


if __name__ == "__main__":
    unittest.main()
