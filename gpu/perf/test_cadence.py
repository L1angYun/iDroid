# SPDX-License-Identifier: GPL-3.0-or-later

import io
import unittest
from contextlib import redirect_stdout

from cadence import intervals, report


def given(swap, submit, target):
    return f"frame info: swap {swap} given with timestamps (us from now): 0; submit_ns={submit} target_ns={target}"


def shown(swap, glass):
    return f"frame info: swap {swap} on the glass 123 us ago; glass_ns={glass}"


class CadenceTest(unittest.TestCase):
    def test_independent_clocks_and_interleaved_reports(self):
        records = [given(1, 1, 100), given(2, 8333334, 16666767), shown(1, 99900000000),
                   given(3, 16666667, 33333434), shown(2, 99916666667), shown(3, 99933333334)]
        gaps, skipped = intervals(records)
        self.assertEqual(gaps["submit"], [8333333, 8333333])
        self.assertEqual(gaps["target"], [16666667, 16666667])
        self.assertEqual(gaps["glass"], [16666667, 16666667])
        self.assertFalse(any(skipped.values()))
        with redirect_stdout(io.StringIO()) as output:
            report(gaps, skipped)
        self.assertIn("submit: 2 intervals, 120.00/s", output.getvalue())
        self.assertIn("glass: 2 intervals, 60.00/s", output.getvalue())
        self.assertEqual(intervals(records, 2, 3)[0]["glass"], [16666667])

    def test_unknown_targets_and_stale_or_lost_glass_reports(self):
        records = [given(1, 10, 90), given(2, 20, 0), given(3, 30, 110),
                   shown(1, 100), shown(2, 0), shown(3, 120), shown(5, 140), shown(6, 130)]
        gaps, skipped = intervals(records)
        self.assertEqual(gaps, {"target": [], "submit": [10, 10], "glass": []})
        self.assertEqual(skipped, {"target": 2, "submit": 0, "glass": 4})
        with self.assertRaises(ValueError):
            report(*intervals(["frame info: swap 99 given with timestamps (us from now): 0"]))


if __name__ == "__main__":
    unittest.main()
