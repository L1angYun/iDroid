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
    String getString(String key, String fallback) { return values.getOrDefault(key, fallback); }
    boolean getBoolean(String key, boolean fallback) { return fallback; }
    SharedPreferences edit() { return this; }
    SharedPreferences putString(String key, String value) { values.put(key, value); return this; }
    void apply() {}
}
class Context {
    static final int MODE_PRIVATE = 0;
    final SharedPreferences prefs = new SharedPreferences();
    SharedPreferences getSharedPreferences(String name, int mode) { return prefs; }
}
public class Gpu {
    static class R { static class string { __RESOURCES__ } }
    enum Device { PHONE, PAD, WATCH, TV, MAC }
    enum Probe { YES, EXPERIMENTAL, APPS, SERVICES }
    static class Attempt { boolean small; }
    static float screen;
    static float allowedRate(Context c, Device device, boolean small) {
        return small ? Math.min(60, screen) : screen;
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
        if (!actual.equals(expected)) throw new AssertionError(actual + " != " + expected);
    }

    public static void main(String[] args) {
        Context c = new Context();
        Device phone = Device.PHONE;
        Probe gpu = Probe.YES;
        String timing = "--phone-timing", step = "--phone-refresh-step";
        check(c, phone, gpu, false, 120, 120);
        PhoneTiming.TIMING.save(c);
        check(c, phone, gpu, false, 90, 90, timing);
        PhoneTiming.STEP.save(c);
        check(c, phone, gpu, false, 119.88f, 120, step);
        PhoneTiming.BOTH.save(c);
        check(c, phone, gpu, false, 144, 144, timing, step);
        check(c, phone, Probe.EXPERIMENTAL, false, 120, 120, timing, step);
        check(c, phone, Probe.APPS, false, 120, 120);
        check(c, phone, Probe.SERVICES, false, 120, 120);
        for (Device d : Device.values()) if (d != phone) check(c, d, gpu, false, 120, 120);
        check(c, phone, gpu, true, 120, 60);
        check(c, phone, gpu, false, 0, 0);
        check(c, phone, gpu, false, 60.1f, 60);
        RefreshMode.HZ60.save(c);
        check(c, phone, gpu, false, 120, 60);
        RefreshMode.HZ30.save(c);
        check(c, phone, gpu, false, 90, 30);
        RefreshMode.AUTO.save(c);
        check(c, phone, gpu, false, 120, 120, timing, step);
        PhoneTiming.OFF.save(c);
        check(c, phone, gpu, false, 120, 120);
        c.prefs.values.put(PhoneTiming.PREF, "future mode");
        check(c, phone, gpu, false, 120, 120);
    }
}
"""


class PhoneTimingOptionsTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires JDK")
    def test_gpu_options(self):
        source = (APP / "src/dev/idroid/panel/Gpu.java").read_text(encoding="utf-8")
        default = re.search(r"static final PhoneTiming DEFAULT_PHONE_TIMING = [^;]+;", source)
        self.assertIsNotNone(default)
        code = "\n".join([default.group(), block(source, "enum PhoneTiming "),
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
