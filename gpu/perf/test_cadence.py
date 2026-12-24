# SPDX-License-Identifier: GPL-3.0-or-later

import io
import unittest
from contextlib import redirect_stdout
from unittest.mock import patch

from cadence import analyze, intervals, main, report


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

    def test_inverted_glass_time_cannot_inflate_the_next_interval(self):
        period = 8_333_333
        records = [shown(i, (1 if i == 4 else i) * period) for i in range(1, 10)]
        gaps, skipped = intervals(records)
        self.assertEqual(gaps["glass"], [period] * 6)
        self.assertEqual(skipped["glass"], 2)

    def test_preserve_time_and_id_high_water_marks_independently(self):
        records = [shown(1, 100), shown(2, 200), shown(3, 0), shown(4, 180),
                   shown(5, 190), shown(6, 200), shown(7, 240), shown(6, 260),
                   shown(7, 270), shown(8, 330)]
        self.assertEqual(intervals(records)[0]["glass"], [100, 90])

    def test_partial_glass_coverage_flags_a_misleading_rate(self):
        period = 8_333_333
        records = []
        for i in range(1, 10):
            records.append(given(i, period * i, period * (i + 1)))
            if i % 3:
                records.append(shown(i, period * i))
        with redirect_stdout(io.StringIO()) as output:
            report(*analyze(records))
        result = output.getvalue()
        self.assertIn("glass: 3 intervals, 120.00/s", result)
        self.assertIn("3/8 adjacent intervals", result)
        self.assertIn("missing 3", result)
        self.assertIn("incomplete", result)
        self.assertNotIn("16.667 ms", result)

    def test_select_gesture_and_locate_real_hitch_across_interleaved_reports(self):
        records = [given(i, i * 8_000_000, i * 8_000_000) for i in range(1, 10)]
        records.extend([shown(3, 1), shown(4, 8_000_001), shown(5, 40_000_001),
                        shown(6, 0), shown(7, 30_000_000), shown(8, 40_000_001)])
        with redirect_stdout(io.StringIO()) as output:
            report(*analyze(records, 3, 8))
        result = output.getvalue()
        self.assertIn("max 32.000 ms (swaps 4-5)", result)
        self.assertIn("2/5 adjacent intervals", result)
        self.assertIn("missing 0, zero 1, repeated 1, reversed 1", result)

    def test_duplicate_id_does_not_invalidate_complete_coverage(self):
        records = [given(i, i * 8, i * 8) for i in range(1, 4)]
        records += [shown(1, 20), shown(2, 30), shown(2, 999), shown(3, 40)]
        with redirect_stdout(io.StringIO()) as output:
            report(*analyze(records))
        self.assertIn("ignored stale IDs 1", output.getvalue())
        self.assertNotIn("incomplete", output.getvalue())

    def test_compare_the_same_swaps_across_clocks_not_independent_maxima(self):
        # The longest submission gap is one frame earlier than the longest
        # display gap. The time origins are deliberately far apart.
        records = [given(1, 1, 50), given(2, 40_000_001, 8_000_050),
                   given(3, 48_000_001, 16_000_050), given(4, 64_000_001, 0),
                   shown(1, 90_000_000_000), shown(2, 90_010_000_000),
                   shown(3, 90_072_000_000), shown(4, 90_102_000_000)]
        with patch("sys.argv", ["cadence.py", "log", "--hitches-ms", "25"]), \
                patch("builtins.open", return_value=io.StringIO("\n".join(records))), \
                redirect_stdout(io.StringIO()) as output:
            main()
        result = output.getvalue()
        self.assertIn("swaps 2-3: glass 62.000 ms, submit 8.000 ms, target 8.000 ms", result)
        self.assertIn("swaps 3-4: glass 30.000 ms, submit 16.000 ms, target unknown", result)
        self.assertNotIn("swaps 1-2: glass", result)

    def test_cli_marks_missing_glass_reports_within_selected_range(self):
        records = [given(i, i * 8, i * 8) for i in range(1, 5)] + [shown(1, 10)]
        with patch("sys.argv", ["cadence.py", "log", "--first", "2", "--last", "4"]), \
                patch("builtins.open", return_value=io.StringIO("\n".join(records))), \
                redirect_stdout(io.StringIO()) as output:
            main()
        result = output.getvalue()
        self.assertIn("glass: unavailable", result)
        self.assertIn("incomplete: 0/2 adjacent intervals, missing 3", result)


if __name__ == "__main__":
    unittest.main()
