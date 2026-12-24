#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare consecutive compositor targets, SwapEnd submissions and physical presentations.

Capture a single gesture with ikernel --log frames. --first and --last select
an inclusive swap ID range from a longer capture. Each clock is differenced
independently. Rates and tails cover adjacent timed swaps only. Missing
reports leave gaps of unknown duration in the measurement. --hitches-ms
compares each long display interval with the same two swaps on the other clocks.
"""

import argparse
import math
import re
import statistics
import sys


class _Clock:
    def __init__(self, keep_swaps):
        self.gaps = []
        self.by_swap = {} if keep_swaps else None
        self.last_id = None
        self.latest = self.previous = 0
        self.skipped = self.reports = self.stale_ids = 0
        self.zero = self.repeated = self.reversed = 0
        self.longest = self.longest_id = 0

    def observe(self, swap, stamp):
        if self.last_id is not None and swap <= self.last_id:
            self.stale_ids += 1
            self.skipped += 1
            return
        self.reports += 1
        # An invalid timestamp breaks adjacency on both sides. Keep the last
        # good time as a floor so a run of stale reports cannot restart the clock.
        if not stamp:
            self.zero += 1
        elif stamp == self.latest:
            self.repeated += 1
            stamp = 0
        elif stamp < self.latest:
            self.reversed += 1
            stamp = 0
        else:
            self.latest = stamp
        if self.last_id is not None:
            if swap == self.last_id + 1 and self.previous and stamp:
                gap = stamp - self.previous
                self.gaps.append(gap)
                if self.by_swap is not None:
                    self.by_swap[swap] = gap
                if gap > self.longest:
                    self.longest, self.longest_id = gap, swap
            else:
                self.skipped += 1
        self.last_id, self.previous = swap, stamp


def analyze(lines, first=0, last=0xffffffff, keep_swaps=False):
    clocks = {stage: _Clock(keep_swaps) for stage in ("target", "submit", "glass")}
    # Use the same observed ID span for all three clocks. In particular,
    # missing reports at either end of the glass stream count against coverage.
    low, high = last, first - 1

    for line in lines:
        match = re.search(r"frame info: swap (\d+) ", line)
        if not match:
            continue
        swap = int(match[1])
        if not first <= swap <= last:
            continue
        given = re.search(r"; submit_ns=(\d+) target_ns=(\d+)", line)
        shown = re.search(r"; glass_ns=(\d+)", line)
        if given:
            clocks["submit"].observe(swap, int(given[1]))
            clocks["target"].observe(swap, int(given[2]))
        elif shown:
            clocks["glass"].observe(swap, int(shown[1]))
        else:
            continue
        low, high = min(low, swap), max(high, swap)
    gaps = {stage: clock.gaps for stage, clock in clocks.items()}
    skipped = {stage: clock.skipped for stage, clock in clocks.items()}
    return gaps, skipped, (clocks, max(0, high - low + 1))


def intervals(lines, first=0, last=0xffffffff):
    """Return the interval and skip dictionaries for existing callers."""
    return analyze(lines, first, last)[:2]


def report(gaps, skipped, coverage=None):
    if not any(gaps.values()):
        raise ValueError("no consecutive samples, need --log frames with submit_ns and target_ns")
    for stage, values in gaps.items():
        details = ""
        if coverage:
            clocks, count = coverage
            clock = clocks[stage]
            if values:
                end = clock.longest_id
                details = f", max {clock.longest / 1e6:.3f} ms (swaps {end - 1}-{end})"
            if len(values) < count - 1:
                details += (f"\n  incomplete: {len(values)}/{count - 1} adjacent intervals, "
                            f"missing {count - clock.reports}, zero {clock.zero}, "
                            f"repeated {clock.repeated}, reversed {clock.reversed}")
            if clock.stale_ids:
                details += f", ignored stale IDs {clock.stale_ids}"
        if not values:
            print(f"{stage}: unavailable (skipped {skipped[stage]}){details}")
            continue
        p95 = sorted(values)[math.ceil(len(values) * 0.95) - 1]
        print(f"{stage}: {len(values)} intervals, {1e9 / statistics.mean(values):.2f}/s, "
              f"median {statistics.median(values) / 1e6:.3f} ms, p95 {p95 / 1e6:.3f} ms, "
              f"skipped {skipped[stage]}{details}")


def hitches(clocks, threshold_ms):
    for end, gap in clocks["glass"].by_swap.items():
        if gap / 1e6 < threshold_ms:
            continue
        values = []
        for stage in ("glass", "submit", "target"):
            duration = clocks[stage].by_swap.get(end)
            text = "unknown" if duration is None else f"{duration / 1e6:.3f} ms"
            values.append(f"{stage} {text}")
        print(f"swaps {end - 1}-{end}: " + ", ".join(values))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", help="ikernel --log frames capture")
    parser.add_argument("--first", type=int, default=0)
    parser.add_argument("--last", type=int, default=0xffffffff)
    parser.add_argument("--hitches-ms", type=float, help="show matching intervals for glass gaps at least this long")
    args = parser.parse_args()
    if not 0 <= args.first <= args.last <= 0xffffffff:
        parser.error("invalid swap ID range")
    if args.hitches_ms is not None and not 0 < args.hitches_ms < math.inf:
        parser.error("--hitches-ms needs a finite positive number")
    try:
        with open(args.trace, errors="replace") as log:
            data = analyze(log, args.first, args.last, keep_swaps=args.hitches_ms is not None)
            report(*data)
            if args.hitches_ms is not None:
                hitches(data[2][0], args.hitches_ms)
    except (OSError, ValueError) as error:
        sys.exit(f"cadence: {error}")


if __name__ == "__main__":
    main()
