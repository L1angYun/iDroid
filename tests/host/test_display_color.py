# SPDX-License-Identifier: GPL-3.0-or-later
"""Exercise the panel's transport and layer colour handoff without an Android device."""
import os
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest

ROOT = Path(__file__).resolve().parents[2]
CC = os.environ.get("CC", shutil.which("cc") or "gcc")

JAVA = r"""
class Build { static class VERSION { static int SDK_INT = 34; } }
class Log { static void w(String t, String msg, Throwable e) {} }
class SurfaceView {
    SurfaceControl sc = new SurfaceControl();
    SurfaceControl getSurfaceControl() { return sc; }
}
class SurfaceControl {
    boolean isValid() { return true; }
    static class Transaction implements AutoCloseable {
        public void close() { Test.closed++; }
        void apply() { Test.applied++; }
    }
}
class DisplayLink {
    static final boolean LOADED = true;
    static PanelView owner;
    static boolean missingPanelColor, oldLibrary;
    static boolean gpu;
    static int calls;
    static float[] matrix;
    static boolean setPanelColor(float[] m) {
        calls++;
        if (oldLibrary) throw new UnsatisfiedLinkError();
        matrix = m;
        return gpu;
    }
    __PANEL_COLOR__
}
class HiddenApiBypass {
    static void invoke(Class<?> cls, Object t, String name, SurfaceControl sc, Object... args) {
        if (name.equals("setColorTransform")) Test.columns = (float[]) args[0];
        else Test.radius = (Float) args[0];
    }
}
class PanelView extends SurfaceView {}
class Test {
    static int applied, closed;
    static float radius;
    static float[] columns;
    public static void main(String[] args) {
        PanelView view = new PanelView();
        DisplayLink.owner = view;
        ColorTransform color = new ColorTransform(view);
        color.target(view);
        float[] warm = {1, .02f, 0, 0, .9f, 0, 0, 0, .7f};
        color.set(warm);
        assert radius == 1f && columns[3] == .02f && DisplayLink.matrix[1] == .02f;
        int sent = DisplayLink.calls;
        int start = applied;
        color.set(warm.clone());
        assert sent == DisplayLink.calls && applied == start;
        DisplayLink.gpu = true;
        color.sync();
        assert radius == 0 && columns[3] == 0 && columns[8] == 1;
        color.set(new float[]{1, 0, 0, 0, .8f, 0, 0, 0, .6f});
        assert DisplayLink.matrix[8] == .6f && applied == start + 1;
        DisplayLink.gpu = false;
        color.sync();
        assert radius == 1f && columns[8] == .6f && applied == start + 2;
        color.target(null);
        view.sc = new SurfaceControl();
        color.target(view);
        assert applied == start + 3 && columns[8] == .6f;
        color.set(new float[]{.998f, 0, 0, 0, 1, 0, 0, 0, .995f});
        assert DisplayLink.matrix[0] == 1 && radius == 0;
        sent = DisplayLink.calls;
        color.set(null);
        assert sent == DisplayLink.calls && applied == start + 4 && closed == applied;
        DisplayLink.oldLibrary = true;
        color.set(warm);
        assert columns[3] == .02f && radius == 1f;
        color.sync();
        assert DisplayLink.calls == sent + 1;
    }
}
"""

NATIVE = r"""
#include <assert.h>
#include <errno.h>
#include <stdatomic.h>
#include <stdint.h>
#include <stdio.h>
#include <sys/types.h>
#include "kernel/display_link.h"
#define MSG_NOSIGNAL 1
#define MSG_DONTWAIT 2
#define SHUT_RDWR 2
static int g_client = 1, wake, limit = 1, n;
static int g_shown = 1;
static float g_alpha = 1;
static struct DisplayPacket packets[20];
static int send(int fd, const void *p, size_t length, int flags) {
    assert(fd == g_client && length == 20 && (flags & MSG_DONTWAIT));
    if (n == limit) { errno = EAGAIN; return -1; }
    memcpy(&packets[n++], p, length);
    return (int)length;
}
static void shutdown(int fd, int how) { (void)fd; (void)how; assert(0); }
static int wake_release_worker_locked(void) { ++wake; return 1; }
__PRODUCTION__
int main(void) {
    queue_color_locked(NULL);
    assert(n == 1 && wake == 1 && packets[0].a);
    float warm[9] = {1,.02f,0, 0,.9f,0, 0,0,.7f};
    queue_color_locked(warm);
    limit = 20;
    flush_color_locked();
    assert(n == 4 && packets[0].a != packets[1].a);
    for (unsigned i = 0; i < 3; ++i) {
        struct DisplayPacket p = display_color_packet(packets[1].a, i, warm);
        assert(memcmp(&p, &packets[1+i], sizeof p) == 0);
    }
    queue_color_locked(warm);
    assert(n == 4);
    queue_color_locked(NULL);
    assert(n == 7 && packets[4].a && packets[4].a != packets[1].a);
    limit = 9;
    warm[8] = .8f;
    queue_color_locked(warm);
    assert(n == 9);
    limit = 20;
    flush_color_locked();
    assert(n == 10 && packets[7].a == packets[9].a);
    uint64_t first = submit_color(kDisplayPanelColor);
    assert(!g_panel_active && !latch_color(first, 0));
    assert(latch_color(first, 1) && g_panel_active);
    assert(!latch_color(first, 1));
    g_alpha = 0;
    assert(update_panel_color() && !g_panel_active);
    g_alpha = 1;
    assert(update_panel_color() && g_panel_active);
    assert(reset_panel_color() && !g_panel_active);
    assert(!latch_color(first, 1) && !g_panel_active);
    first = submit_color(kDisplayPanelColor);
    uint64_t plain = submit_color(0);
    assert(!latch_color(first, 1) && !g_panel_active);
    assert(!latch_color(plain, 1));
    assert(latch_color(submit_color(kDisplayPanelColor), 1));
    assert(latch_color(submit_color(0), 1) && !g_panel_active);
}
"""


class DisplayColorTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which(CC), "requires a C compiler")
    def test_queue_and_latch(self):
        source = (ROOT / "app/jni/display.c").read_text(encoding="utf-8")
        code = source[source.index("static float g_panel_matrix"):source.index("struct FrameRelease {")]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "color.c").write_text(NATIVE.replace("__PRODUCTION__", code), encoding="utf-8")
            subprocess.run([CC, "-std=c11", "-Wall", "-Wextra", "-Werror", "-I", str(ROOT),
                            "color.c", "-o", "color"], cwd=path, check=True, timeout=30)
            subprocess.run([str(path / "color")], check=True, timeout=10)

    @unittest.skipUnless(shutil.which("javac") and shutil.which("java"), "requires a JDK")
    def test_surface_fallback(self):
        source = (ROOT / "app/src/dev/idroid/panel/ColorTransform.java").read_text(encoding="utf-8")
        production = "\n".join(line for line in source.splitlines()
                               if not line.startswith(("package ", "import android.", "import org.")))
        link = (ROOT / "app/src/dev/idroid/panel/DisplayLink.java").read_text(encoding="utf-8")
        begin = link.index("static synchronized boolean panelColor(")
        panel_color = link[begin:link.index("\n    }", begin) + 6]
        with tempfile.TemporaryDirectory() as directory:
            path = Path(directory)
            (path / "Test.java").write_text(production + JAVA.replace("__PANEL_COLOR__", panel_color),
                                             encoding="utf-8")
            subprocess.run(["javac", "-encoding", "UTF-8", "Test.java"], cwd=path, check=True, timeout=30)
            subprocess.run(["java", "-ea", "-cp", ".", "Test"], cwd=path, check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
