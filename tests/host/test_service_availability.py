# SPDX-License-Identifier: GPL-3.0-or-later
"""The optional availability trace must not echo guest input or log normal boots."""
from pathlib import Path
import shutil
import subprocess
import tempfile
import unittest


ROOT = Path(__file__).resolve().parents[2]
CXX = shutil.which("g++") or shutil.which("clang++")
CHECK = r"""
#include "availability.h"
#include <cassert>
#include <cstdio>
#include <string>

namespace idroid {
uint32_t g_log_mask;
std::string output;
void logf(const char* fmt, ...) {
    char buf[256];
    va_list args;
    va_start(args, fmt);
    vsnprintf(buf, sizeof buf, fmt, args);
    va_end(args);
    output += buf;
    output.push_back('\n');
}
}
int main() {
    using namespace idroid;
    availability::start("coreauthd");
    availability::match("AppleCredentialManager", true);
    assert(output.empty());
    g_log_mask = static_cast<uint32_t>(Log::kAvailability);
    availability::start("Preferences-SECRET");
    availability::match("AppleKeyStore", true);
    assert(output.empty());
    availability::start("biometrickitd");
    assert(output.find("biometrickitd start") != std::string::npos);
    output.clear();
    availability::match("Unknown-SECRET", false);
    assert(output.empty());
    availability::match("ApplePearl-SECRET", false);
    assert(output.find("Pearl absent") != std::string::npos);
    assert(output.find("SECRET") == std::string::npos);
    output.clear();
    availability::match("ApplePearl-SECRET", false);
    assert(output.empty());
    availability::match("ApplePearl-SECRET", true);
    assert(output.find("Pearl present") != std::string::npos);
    availability::start("cameracaptured");
    availability::front_request();
    assert(output.find("cameracaptured front-request") != std::string::npos);
    assert(output.find("SECRET") == std::string::npos);
    availability::start("other");
    output.clear();
    availability::front_request();
    availability::match("ApplePearl", false);
    assert(output.empty());
}
"""


class AvailabilityTest(unittest.TestCase):
    @unittest.skipUnless(CXX, "requires a C++17 compiler")
    def test_coarse_events_only(self):
        with tempfile.TemporaryDirectory() as folder:
            exe = Path(folder) / "check.exe"
            subprocess.run([CXX, "-std=c++17", "-Wall", "-Wextra", "-Werror",
                            "-I", str(ROOT / "kernel"), "-x", "c++", "-", "-o", str(exe)],
                           input=CHECK, text=True, check=True, timeout=60)
            subprocess.run([str(exe)], check=True, timeout=10)


if __name__ == "__main__":
    unittest.main()
