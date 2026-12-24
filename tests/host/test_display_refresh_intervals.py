# SPDX-License-Identifier: GPL-3.0-or-later
"""Real registry function and guest clock units; inherited #278 fixture."""
from pathlib import Path
import os
import shutil
import subprocess
import tempfile
import unittest
ROOT = Path(__file__).resolve().parents[2]
def block(source, signature):
    start=source.index(signature); end=source.index("{",start)+1; depth=1
    while depth:
        depth+=(source[end]=="{")-(source[end]=="}"); end+=1
    return source[start:end]

NATIVE = r"""
#include <algorithm>
#include <cassert>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <string>
#include <vector>
#include "kernel/commpage.h"
#include "kernel/identity.h"
namespace commpage = idroid::commpage;
namespace hostlink { int g_refresh_hz = 60; }
namespace identity {
using idroid::identity::Identity;
bool is_phone = true;
bool phone() { return is_phone; }
bool mac() { return false; }
}
uint32_t g_panel_width = 0, g_panel_height = 0;
bool g_phone_timing = false;
bool g_phone_refresh_step = false;
#define kPanelWidth (g_panel_width ? g_panel_width : 1170u)
#define kPanelHeight (g_panel_height ? g_panel_height : 2532u)
constexpr uint32_t kPanelPpi = 460;
__VALUES__
struct Node { std::string cls; Value props; };
std::vector<Node> g_nodes;
__FUNCTIONS__
void check(bool ok, const char* reason) {
  if (!ok) { fprintf(stderr, "%s\n", reason); exit(1); }
}
uint64_t number(const Value& dict, const char* key) {
  const Value* v = dict.get(key);
  check(v && v->t == Value::kNumber && v->bits == 64, "refresh field must be a 64-bit integer");
  return v->num;
}
void registry() {
  for (int hz : {30, 60, 90, 120, 144, 240}) {
    hostlink::g_refresh_hz = hz;
    Node phone{"IOMobileFramebufferShim", {}}, mac = phone, other{"OtherDisplay", {}};
    Value timings, elem, axis;
    timings.t = Value::kArray;
    set_prop(axis, "Active", make_num(1170, 32));
    set_prop(elem, "HorizontalAttributes", axis);
    set_prop(elem, "VerticalAttributes", axis);
    timings.arr.push_back(elem);
    set_prop(mac.props, "TimingElements", timings);
    g_nodes = {phone, mac, other};
    sync_display_timing();
    for (unsigned i : {0u, 1u}) {
      const Value* rate = g_nodes[i].props.get("IOMFBDisplayRefresh");
      check(rate && rate->t == Value::kDict, "refresh dictionary missing from the phone framebuffer");
      check(rate->dict.size() == 6, "refresh dictionary shape");
      const uint64_t fixed = number(*rate, "displayMinRefreshInterval");
      const uint64_t ticks = number(*rate, "displayMinRefreshIntervalMachTime");
      check(fixed == (uint64_t{1} << 32) / hz, "refresh seconds must be 32.32, not nanoseconds");
      check(ticks == idroid::commpage::kFrequency / hz, "refresh ticks must use the guest clock, not Android ns");
      check(number(*rate, "displayMaxRefreshInterval") == fixed &&
            number(*rate, "displayMaxRefreshIntervalMachTime") == ticks,
            "fixed session must not claim an unsupported adaptive range");
      check(!number(*rate, "displayRefreshStep") && !number(*rate, "displayRefreshStepMachTime"),
            "fixed session must not invent refresh steps");
    }
    check(!g_nodes[2].props.get("IOMFBDisplayRefresh"), "unrelated service changed");
    const Value& attrs = *g_nodes[1].props.get("TimingElements")->arr[0].get("VerticalAttributes");
    check(attrs.get("PreciseSyncRate")->num == (uint64_t(hz) << 16), "existing mode timing lost");
    check(!g_nodes[0].props.get("TimingElements"), "phone must not invent a timing mode");
  }
  // A second boot/process must replace the old rate rather than retain a 60 Hz answer.
  hostlink::g_refresh_hz = 60; sync_display_timing();
  hostlink::g_refresh_hz = 120; sync_display_timing();
  check(number(*g_nodes[0].props.get("IOMFBDisplayRefresh"), "displayMinRefreshIntervalMachTime") == 200000,
        "reused registry retained 60 Hz");
  hostlink::g_refresh_hz = 0;
  g_nodes = {{"IOMobileFramebufferShim", {}}};
  sync_display_timing();
  check(!g_nodes[0].props.get("IOMFBDisplayRefresh"), "unknown rate advertised a capability");
  puts("registry: phone without timings, Mac timing, 30/60/90/120/144/240 Hz and guest tick units passed");
}
void field(const Value& dict, const char* key, uint32_t expected) {
  const Value* v = dict.get(key);
  check(v && v->t == Value::kNumber && v->bits == 32 && v->num == expected, key);
}
void axis(const Value& mode, const char* key, uint32_t active, uint32_t total, uint32_t hz) {
  const Value* attrs = mode.get(key);
  check(attrs && attrs->t == Value::kDict, key);
  field(*attrs, "Active", active);
  field(*attrs, "Total", total);
  field(*attrs, "SyncRate", hz << 16);
  field(*attrs, "PreciseSyncRate", hz << 16);
}
void phone_timing() {
  const Node empty{"IOMobileFramebufferShim", {}};
  g_panel_width = 1200;
  g_panel_height = 2608;
  hostlink::g_refresh_hz = 120;
  g_nodes = {empty};
  sync_display_timing();
  check(!g_nodes[0].props.get("TimingElements"), "a panel override alone enabled phone timing");
  g_phone_timing = true;
  identity::is_phone = false;
  sync_display_timing();
  check(!g_nodes[0].props.get("TimingElements"), "phone timing appeared on another device");
  identity::is_phone = true;
  hostlink::g_refresh_hz = 0;
  sync_display_timing();
  check(!g_nodes[0].props.get("TimingElements"), "mode advertised without a refresh rate");

  // Keep a second phone with a pre-existing preferred ID and transform alongside the bare shim.
  Value old, modes;
  set_prop(old, "ID", make_num(42, 32));
  set_prop(old, "HorizontalAttributes", Value{});
  set_prop(old, "VerticalAttributes", Value{});
  modes.t = Value::kArray;
  modes.arr.push_back(old);
  Node configured = empty;
  set_prop(configured.props, "TimingElements", modes);
  set_prop(configured.props, "IOFBTransform", make_num(1, 32));
  g_nodes = {empty, configured, {"OtherDisplay", {}}};
  for (uint32_t hz : {120u, 90u, 60u, 120u}) {
    hostlink::g_refresh_hz = hz;
    sync_display_timing();
    for (unsigned i : {0u, 1u}) {
      const Value& props = g_nodes[i].props;
      const Value* timings = props.get("TimingElements");
      check(timings && timings->t == Value::kArray && timings->arr.size() == 1, "missing or duplicate phone mode");
      const Value& mode = timings->arr.front();
      field(mode, "ID", i ? 42 : 1);
      axis(mode, "HorizontalAttributes", 1200, 1280, hz);
      axis(mode, "VerticalAttributes", 2608, 2668, hz);
      if (i) {
        field(props, "IOFBTransform", 1);
      } else {
        const Value* preferred = mode.get("IsPreferred");
        check(preferred && preferred->t == Value::kBool && preferred->b, "phone mode is not preferred");
        check(!props.get("IOFBTransform"), "portrait phone acquired a rotation");
      }
      check(!props.get("DisplayAttributes") && !props.get("IOMFBUUID"), "phone acquired a TV identity");
      const Value* refresh = props.get("IOMFBDisplayRefresh");
      check(refresh && number(*refresh, "displayMinRefreshIntervalMachTime") == commpage::kFrequency / hz,
            "refresh interval and phone timing disagree");
    }
    check(!g_nodes[2].props.get("TimingElements"), "phone timing changed another service");
  }
  g_panel_width = g_panel_height = 0;
  g_nodes = {empty};
  sync_display_timing();
  const Value* timings = g_nodes[0].props.get("TimingElements");
  check(timings && timings->arr.size() == 1, "native panel missing timing");
  axis(timings->arr.front(), "HorizontalAttributes", 1170, 1250, 120);
  axis(timings->arr.front(), "VerticalAttributes", 2532, 2592, 120);
  puts("phone timing: opt-in, panel dimensions, orientation, existing mode and refresh changes passed");
}
void refresh_step() {
  for (bool phone : {false, true}) for (bool mode : {false, true}) {
    identity::is_phone = phone;
    g_phone_timing = mode;
    g_nodes = {{"IOMobileFramebufferShim", {}}};
    for (bool enable : {false, true, false}) for (int hz : {60, 90, 120, 144}) {
      hostlink::g_refresh_hz = hz;
      g_phone_refresh_step = enable;
      sync_display_timing();
      const Value& props = g_nodes.front().props;
      const Value& rate = *props.get("IOMFBDisplayRefresh");
      const bool use = phone && enable;
      check(number(rate, "displayRefreshStep") == (use ? (uint64_t{1} << 32) / hz : 0),
            "incorrect 32.32 phone step");
      check(number(rate, "displayRefreshStepMachTime") == (use ? commpage::kFrequency / hz : 0),
            "incorrect Mach phone step");
      check(number(rate, "displayMinRefreshInterval") == number(rate, "displayMaxRefreshInterval") &&
            number(rate, "displayMinRefreshIntervalMachTime") == number(rate, "displayMaxRefreshIntervalMachTime"),
            "step changed the fixed range");
      check(bool(props.get("TimingElements")) == (phone && mode), "step selected a different mode");
    }
  }
  puts("phone step: seconds, Mach ticks, independent modes, reset and other devices passed");
}
void heartbeat() {
  identity::Identity model{};
  check(animation_clock(120, true, model) == 120, "14 changed clock");
  strcpy(model.os_build, "24C101");
  strcpy(model.board, "V64AP");
  strcpy(model.machine, "iPhone19,3");
  check(animation_clock(120, true, model) == 120, "18 changed clock");
  strcpy(model.machine, "iPhone17,1");
  check(animation_clock(120, true, model) == 120, "wrong board");
  strcpy(model.board, "D93AP");
  for (int hz : {30, 60, 90, 120, 144, 240}) {
    check(animation_clock(hz, false, model) == hz, "disabled clock changed");
    check(animation_clock(hz, true, model) == (hz == 120 ? 240 : hz), "unexpected clock");
  }
  strcpy(model.os_build, "24B156");
  check(animation_clock(120, true, model) == 120, "unsupported build");
  puts("Core Animation clock: fixed panel, opt-in, model and build gates passed");
}
int main() { registry(); phone_timing(); refresh_step(); heartbeat(); }
"""

class DisplayRefreshIntervalsTest(unittest.TestCase):
    @unittest.skipUnless(shutil.which(os.environ.get("CXX","c++")), "requires a C++ compiler")
    def test_phone_interval_dictionary(self):
        source=(ROOT/"kernel/iokit.cpp").read_text()
        values="struct DictEntry;\n"+source[source.index("struct Value {"):source.index("bool equal(const Value&")]
        functions="\n".join(block(source,s) for s in ("Value make_num(","void set_prop(","void sync_display_timing("))
        functions+="\n"+block((ROOT/"kernel/main.cpp").read_text(encoding="utf-8"), "int animation_clock(")
        text=NATIVE.replace("__VALUES__",values).replace("__FUNCTIONS__",functions)
        with tempfile.TemporaryDirectory() as d:
            p=Path(d); (p/"refresh.cpp").write_text(text)
            # The Windows MinGW toolchain lacks the sanitizer runtimes.
            sanitize = [] if os.name == "nt" else ["-fsanitize=address,undefined"]
            subprocess.run([os.environ.get("CXX","c++"),"-std=c++20","-O1","-g","-Wall","-Wextra","-Werror",
                            *sanitize,"-fno-omit-frame-pointer","-I",str(ROOT),str(p/"refresh.cpp"),"-o",str(p/"refresh")],check=True,timeout=60)
            subprocess.run([str(p/"refresh")],check=True,timeout=30)
if __name__=="__main__": unittest.main()
