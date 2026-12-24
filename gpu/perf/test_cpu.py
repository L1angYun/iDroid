# SPDX-License-Identifier: GPL-3.0-or-later

import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest

SCRIPT = Path(__file__).with_name("cpu.sh")


class CpuTest(unittest.TestCase):
    def test_counts_ticks_with_spaces_and_parentheses_in_comm(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            # Execute the sampler's actual device shell, substituting only the device
            # files and commands. The two snapshots run without an Android device.
            adb = root / "adb"
            # Git Bash needs a Unix shebang and the sed replacement below
            # interprets Windows path separators as escapes.
            adb.write_bytes(b"""#!/bin/sh
case "$2" in
    sh)
        input=$(cat)
        case "$input" in *'/root/sbin/launchd'*) exit 0;; esac
        {
            echo 'pidof() { case "$1" in ikernel) echo 41 42 43;; esac; }'
            echo 'sleep() { cp -R "$FIXTURE/after/." "$FIXTURE/proc/"; }'
            printf '%s\\n' "$input" | sed "s@/proc/@$FIXTURE/proc/@g"
        } | sh;;
    *'/proc/stat'*) printf '%s\\n' 'cpu 10 0 5 50 0 0 0' 'cpu 20 0 5 55 0 0 0';;
    *) exit 0;;
esac
""")
            adb.chmod(0o755)
            for snapshot, delta in (("proc", 0), ("after", 1)):
                for pid, name, step in ((41, "Photo ) Editor", 50), (42, "Settings", 10)):
                    task = root / snapshot / str(pid)
                    task.mkdir(parents=True)
                    (task / "comm").write_bytes((name + "\n").encode())
                    # State is field 3; user and system ticks are fields 14 and 15.
                    fields = ["S"] + ["0"] * 10 + [str(100 + step * delta), str(5 + 2 * delta)] + ["0"] * 37
                    (task / "stat").write_bytes((f"{pid} ({name}) " + " ".join(fields) + "\n").encode())
            env = dict(os.environ, PATH=tmp + os.pathsep + os.environ["PATH"],
                       ANDROID_SERIAL="fixture", IDROID_TARGET="shell", FIXTURE=root.as_posix())
            if os.name == "nt":
                # Windows Python often installs python.exe without a python3 command.
                env["FIXTURE_PYTHON"] = Path(sys.executable).as_posix()
                (root / "python3").write_bytes(b'#!/bin/sh\nexec "$FIXTURE_PYTHON" "$@"\n')
            result = subprocess.run(["bash", str(SCRIPT), "1"], env=env, capture_output=True,
                                    text=True, timeout=10, check=True)
            self.assertIn("64% of one CPU over 1 s, 2 processes", result.stdout)
            self.assertIn("52%  Photo ) Editor", result.stdout)
            self.assertIn("12%  Settings", result.stdout)


if __name__ == "__main__":
    unittest.main()
