// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <algorithm>
#include <array>
#include <cmath>
#include <cstdint>
#include <cstring>

#include "reims_graphics_wire.h"

// The display's UNORM view reads encoded sRGB. Use the existing present
// shader's pre- and post-gamma stages around the linear-light panel matrix.
// The next accepted PRESENT_SURFACE latches all staged changes together.
class PanelColor {
 public:
  // Called under the host's present lock. The caller normalizes neutral
  // calibrations to identity. A missing panel clears every active stage.
  template <typename Emit>
  bool stage(uint32_t transaction, const float* matrix, Emit&& emit) {
    std::array<float, 9> next = kIdentity;
    if (matrix && std::all_of(matrix, matrix + 9, [](float x) { return std::isfinite(x); }))
      std::copy_n(matrix, 9, next.begin());
    const bool active = next != kIdentity;
    if (next == previous_) return active;
    if (active) {
      // A ramp of Night Shift or True Tone changes only the matrix.
      const bool enable = previous_ == kIdentity;
      if (enable) gamma<RGFX_COLOR_PRE_GAMMA, 256>(transaction, emit);
      Part<3> rows{message(transaction, RGFX_COLOR_MATRIX, 3, 0, 3), {}};
      for (unsigned i = 0; i < 3; ++i)
        rows.entries[i] = {bits(next[i * 3]), bits(next[i * 3 + 1]), bits(next[i * 3 + 2]), 0};
      emit(rows);
      if (enable) gamma<RGFX_COLOR_POST_GAMMA, 1024>(transaction, emit);
    } else {
      for (uint32_t stage : {RGFX_COLOR_PRE_GAMMA, RGFX_COLOR_MATRIX, RGFX_COLOR_POST_GAMMA})
        emit(message(transaction, stage, 0, 0, 0));
    }
    previous_ = next;
    return active;
  }

 private:
  static constexpr std::array<float, 9> kIdentity = {1, 0, 0, 0, 1, 0, 0, 0, 1};
  std::array<float, 9> previous_ = kIdentity;

  static uint32_t bits(float value) {
    uint32_t word;
    static_assert(sizeof value == sizeof word);
    std::memcpy(&word, &value, sizeof word);
    return word;
  }

  template <unsigned Count>
  struct Part {
    RgfxDisplayColor command;
    RgfxColorEntry entries[Count];
  };

  static RgfxDisplayColor message(uint32_t transaction, uint32_t stage, uint32_t count,
                                  uint32_t first, uint32_t part) {
    RgfxDisplayColor command = {};
    command.header.type = RGFX_CMD_DISPLAY_COLOR;
    command.transaction_id = transaction;
    command.stage = stage;
    command.entry_count = count;
    command.first_entry = first;
    command.part_entries = part;
    return command;
  }

  // Linear interpolation between the 1024 encoding samples stays within
  // 0.07 of one 8-bit step even at the dark end of the sRGB curve.
  template <uint32_t Stage, unsigned N, typename Emit>
  static void gamma(uint32_t transaction, Emit& emit) {
    constexpr unsigned kPart = RGFX_COLOR_PART_ENTRIES;
    static_assert(N % kPart == 0 && N <= RGFX_COLOR_MAX_ENTRIES);
    static const auto table = [] {
      std::array<RgfxColorEntry, N> result;
      for (unsigned i = 0; i < N; ++i) {
        const double x = static_cast<double>(i) / (N - 1);
        const double y = Stage == RGFX_COLOR_PRE_GAMMA
            ? (x <= 0.04045 ? x / 12.92 : std::pow((x + 0.055) / 1.055, 2.4))
            : (x <= 0.0031308 ? 12.92 * x : 1.055 * std::pow(x, 1.0 / 2.4) - 0.055);
        const uint32_t v = bits(static_cast<float>(y));
        result[i] = {v, v, v, 0};
      }
      return result;
    }();
    Part<kPart> part;
    for (unsigned first = 0; first < N; first += kPart) {
      part.command = message(transaction, Stage, N, first, kPart);
      std::copy_n(table.begin() + first, kPart, part.entries);
      emit(part);
    }
  }
};
