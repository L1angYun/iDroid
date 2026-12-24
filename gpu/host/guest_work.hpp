// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <fcntl.h>
#include <stdint.h>
#include <stdio.h>
#include <unistd.h>

#include <algorithm>
#include <charconv>
#include <vector>

// A guest main thread can spend most of a refresh preparing a frame even
// when the host copies the final picture in well under a millisecond. Keep
// SpringBoard's and the busiest app's CPU time as lower bounds for the guest
// session. Never add overlapping work or count time asleep as work.
class GuestWork {
 public:
  using Read = bool (*)(int32_t, uint64_t*, int*);

  GuestWork() = default;
  GuestWork(const GuestWork&) = delete;
  GuestWork& operator=(const GuestWork&) = delete;

  // Only the first field counts time executing. The other two count time on
  // the run queue and scheduling events. Require the separator even on a short read.
  static bool parse_runtime(const char* buf, size_t n, uint64_t* ns) {
    uint64_t value;
    const auto result = std::from_chars(buf, buf + n, value);
    if (result.ec != std::errc{} || result.ptr == buf + n || *result.ptr != ' ') return false;
    *ns = value;
    return true;
  }

  // Keep one descriptor per tracked thread (shell and active app). Steady-state
  // measurement takes one pread per thread, without reopening the file.
  static bool runtime(int32_t tid, uint64_t* ns, int* cache = nullptr) {
    int fd = cache ? *cache : -1;
    if (fd < 0) {
      char path[48];
      snprintf(path, sizeof path, "/proc/%d/schedstat", tid);
      fd = open(path, O_RDONLY | O_CLOEXEC);
    }
    if (fd < 0) return false;
    char buf[96];
    const ssize_t n = pread(fd, buf, sizeof buf, 0);
    const bool valid = n > 0 && parse_runtime(buf, static_cast<size_t>(n), ns);
    if (cache && valid)
      *cache = fd;
    else {
      close(fd);
      if (cache) *cache = -1;
    }
    return valid;
  }

  // Only threads actually in the accepted guest session are eligible.
  void members(const std::vector<int32_t>& ids, int32_t shell = 0) {
    if (shell_.id != shell) {
      shell_.select(shell);
      retry_shell_at_ = 0;
    }
    // Refreshing the roster must not restart a round. At low frame rates
    // the last apps could otherwise wait longer than kStaleNs every time.
    if (std::equal(ids.begin(), ids.end(), apps_.begin(), apps_.end(),
                   [](int32_t id, const Counter& c) { return id == c.id; })) return;
    size_t resume = 0;
    for (size_t i = 0; i < apps_.size(); ++i) {
      auto it = std::find(ids.begin(), ids.end(), apps_[(cursor_ + i) % apps_.size()].id);
      if (it != ids.end()) {
        resume = static_cast<size_t>(it - ids.begin());
        break;
      }
    }
    std::vector<Counter> next;
    next.reserve(ids.size());
    for (int32_t id : ids) {
      auto it = std::find_if(apps_.begin(), apps_.end(), [id](const Counter& c) { return c.id == id; });
      next.push_back(it == apps_.end() ? Counter{id} : *it);
    }
    apps_.swap(next);
    cursor_ = resume;
    if (std::find(ids.begin(), ids.end(), active_.id) == ids.end()) active_.select(0);
  }

  void forget(int32_t id) {
    for (Counter& c : apps_)
      if (c.id == id) c = Counter{id};
    if (active_.id == id) active_.select(0);
    if (shell_.id == id) shell_.select(0);
  }

  // SpringBoard can finish animating an app switch or the Dynamic Island
  // before two app scans. Sample its main thread independently from the
  // first report, even when all other apps are idle.
  int64_t sample(int64_t now, int64_t period, Read read_ns) {
    const int64_t app = sample_app(now, period, read_ns);
    if (!shell_.id || now < retry_shell_at_) return app;
    uint64_t count = 0;
    if (!read_ns(shell_.id, &count, &shell_.fd)) {
      shell_.reset();
      retry_shell_at_ = now + kScanNs;
      return app;
    }
    return std::max(app, shell_.interval(now, period, count));
  }

 private:
  struct Tracked {
    int32_t id = 0;
    int fd = -1;
    int64_t at = 0, previous_period = 0;
    uint64_t ns = 0;

    ~Tracked() { reset(); }

    void reset() {
      if (fd >= 0) close(fd);
      fd = -1;
      previous_period = 0;
    }

    void select(int32_t tid) {
      if (id == tid) return;
      reset();
      id = tid;
    }

    int64_t interval(int64_t now, int64_t period, uint64_t count) {
      const int64_t gap = now - at;
      const bool pair = previous_period == period && period > 0 && period <= 50000000 &&
                        gap > 0 && gap <= 50000000 && gap < 4 * period && count > ns;
      const uint64_t delta = pair ? count - ns : 0;
      ns = count;
      at = now;
      previous_period = period;
      // A counter reset or delayed accounting cannot count for more than
      // one thread could have spent executing in this interval.
      return pair && delta <= uint64_t(gap) ? static_cast<int64_t>(delta) : 0;
    }
  };

  // Sample at most one other candidate per report, even after an app
  // switch. A changed thread, missing count or long gap needs a fresh pair.
  int64_t sample_app(int64_t now, int64_t period, Read read_ns) {
    if (apps_.empty()) return 0;
    Counter& scan = apps_[cursor_];
    cursor_ = (cursor_ + 1) % apps_.size();
    const bool due = scan.at < 0 || now - scan.at >= kScanNs;
    uint64_t count = 0;
    bool valid = false;
    if (due) {
      valid = read_ns(scan.id, &count, active_.id == scan.id ? &active_.fd : nullptr);
      const int64_t dt = now - scan.at;
      scan.load = 0;
      if (valid && scan.valid && count >= scan.ns && dt >= kScanNs && dt <= kStaleNs) {
        const uint64_t busy = count - scan.ns;
        if (busy <= uint64_t(dt)) scan.load = int(1024 * busy / dt);
      }
      scan.ns = count;
      scan.at = now;
      scan.valid = valid;
      int best = 127;  // Ignore apps using less than an eighth of one CPU.
      int32_t selected = 0;
      for (const Counter& c : apps_) {
        if (c.load > best && now - c.at <= kStaleNs) {
          selected = c.id;
          best = c.load;
        }
      }
      active_.select(selected);
    }
    if (!active_.id) return 0;
    if ((!due || active_.id != scan.id) && !read_ns(active_.id, &count, &active_.fd)) {
      // An exited task can still be on the roster until the next rescan.
      // Retry at the candidate scan rate instead of reopening it every frame.
      forget(active_.id);
      return 0;
    }
    return active_.interval(now, period, count);
  }

  static constexpr int64_t kScanNs = 500000000, kStaleNs = 2000000000;
  struct Counter {
    int32_t id;
    uint64_t ns = 0;
    int64_t at = -1;
    int load = 0;
    bool valid = false;
  };
  std::vector<Counter> apps_;
  Tracked active_, shell_;
  int64_t retry_shell_at_ = 0;
  size_t cursor_ = 0;
};
