// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cmath>
#include <cstring>

#include "../../kernel/display_link.h"

// DisplayOut holds its link lock here. A nonblocking sender may have to
// resend from row zero. Never expose a partial update to the render thread.
class DisplayColorRows {
 public:
  void receive(const DisplayPacket& p) {
    if (p.magic == kDisplayColorRow0) {
      sequence_ = p.a;
      next_ = 0;
    }
    if (!p.a || sequence_ != p.a || next_ >= 3 || p.magic != kDisplayColorRow0 + (next_ << 24)) {
      sequence_ = 0;
      return;
    }
    std::memcpy(pending_ + 3 * next_, &p.b, 3 * sizeof(float));
    if (++next_ != 3) return;
    sequence_ = 0;
    for (float value : pending_)
      if (!std::isfinite(value)) return;
    std::memcpy(current_, pending_, sizeof current_);
    ready_ = true;
  }

  bool take(float matrix[9]) {
    if (!ready_) return false;
    std::memcpy(matrix, current_, sizeof current_);
    active_ = true;
    return true;
  }

  bool active() const { return active_; }

 private:
  uint32_t sequence_ = 0, next_ = 0;
  bool ready_ = false, active_ = false;
  float pending_[9] = {}, current_[9] = {};
};
