#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-3.0-or-later
"""Compare consecutive compositor targets, SwapEnd submissions and physical presentations.

Capture a single gesture with ikernel --log frames. --first and --last select
an inclusive swap ID range from a longer capture. Each clock is differenced
independently. Missing or unmatched reports never become zero-length frames.
"""

import argparse
import math
import re
import statistics
import sys


def intervals(lines, first=0, last=0xffffffff):
    previous = {}
    gaps = {"target": [], "submit": [], "glass": []}
    skipped = dict.fromkeys(gaps, 0)

    def observe(stage, swap, stamp):
        old = previous.get(stage)
        if old is not None:
            prior, time = old
            if swap == prior + 1 and time > 0 and stamp > time:
                gaps[stage].append(stamp - time)
            else:
                skipped[stage] += 1
        previous[stage] = swap, stamp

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
            observe("submit", swap, int(given[1]))
            observe("target", swap, int(given[2]))
        elif shown:
            observe("glass", swap, int(shown[1]))
    return gaps, skipped


def report(gaps, skipped):
    if not any(gaps.values()):
        raise ValueError("no consecutive samples, need --log frames with submit_ns and target_ns")
    for stage, values in gaps.items():
        if not values:
            print(f"{stage}: unavailable (skipped {skipped[stage]})")
            continue
        p95 = sorted(values)[math.ceil(len(values) * 0.95) - 1]
        print(f"{stage}: {len(values)} intervals, {1e9 / statistics.mean(values):.2f}/s, "
              f"median {statistics.median(values) / 1e6:.3f} ms, p95 {p95 / 1e6:.3f} ms, "
              f"skipped {skipped[stage]}")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("trace", help="ikernel --log frames capture")
    parser.add_argument("--first", type=int, default=0)
    parser.add_argument("--last", type=int, default=0xffffffff)
    args = parser.parse_args()
    if not 0 <= args.first <= args.last <= 0xffffffff:
        parser.error("invalid swap ID range")
    try:
        with open(args.trace, errors="replace") as log:
            report(*intervals(log, args.first, args.last))
    except (OSError, ValueError) as error:
        sys.exit(f"cadence: {error}")


if __name__ == "__main__":
    main()
