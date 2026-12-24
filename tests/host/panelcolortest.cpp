// SPDX-License-Identifier: GPL-3.0-or-later
// c++ -std=c++17 -Iwork/src/reims-vgpu/crates/reims-vgpu-graphics/include tests/host/panelcolortest.cpp
#include "../../gpu/host/panel_color.hpp"

#include <cassert>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <limits>
#include <vector>

// Model the display's staging rules using only what was posted to the control ring.
struct Wire {
  std::vector<RgfxColorEntry> stages[4];
  unsigned messages[4] = {};
  uint32_t transaction = 0;

  template <typename Record>
  void operator()(const Record& record) {
    RgfxDisplayColor msg;
    std::memcpy(&msg, &record, sizeof msg);
    assert(msg.header.type == RGFX_CMD_DISPLAY_COLOR && msg.transaction_id == transaction);
    assert(msg.display == 0 && msg.stage >= RGFX_COLOR_PRE_GAMMA && msg.stage <= RGFX_COLOR_POST_GAMMA);
    assert(msg.entry_count <= RGFX_COLOR_MAX_ENTRIES && msg.part_entries <= RGFX_COLOR_PART_ENTRIES);
    assert(msg.first_entry + msg.part_entries <= msg.entry_count);
    assert(sizeof record == sizeof msg + msg.part_entries * sizeof(RgfxColorEntry));
    auto& table = stages[msg.stage];
    if (!msg.first_entry) table.clear();
    assert(table.size() == msg.first_entry);
    ++messages[msg.stage];
    table.resize(table.size() + msg.part_entries);
    if (msg.part_entries)
      std::memcpy(table.data() + msg.first_entry, reinterpret_cast<const uint8_t*>(&record) + sizeof msg,
                  msg.part_entries * sizeof(RgfxColorEntry));
  }
};

static float value(uint32_t bits) {
  float f;
  std::memcpy(&f, &bits, sizeof f);
  return f;
}

static double gamma(const std::vector<RgfxColorEntry>& table, double x) {
  double location = x * (table.size() - 1);
  size_t i = std::min(static_cast<size_t>(location), table.size() - 2);
  const auto& a = table[i];
  const auto& b = table[i + 1];
  assert(a.x == a.y && a.y == a.z && a.w == 0 && value(a.x) <= value(b.x));
  return value(a.x) + (value(b.x) - value(a.x)) * (location - i);
}

int main() {
  PanelColor color;
  Wire wire;
  float neutral[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
  float tint[9] = {0.95f, 0.02f, 0, 0.03f, 0.87f, 0.04f, 0, 0, 0.72f};
  auto stage = [&](const float* matrix) {
    return color.stage(++wire.transaction, matrix, wire);
  };
  assert(!stage(nullptr) && !stage(neutral));
  assert(!wire.messages[1] && !wire.messages[2] && !wire.messages[3]);
  assert(stage(tint));
  assert(wire.messages[1] == 1 && wire.messages[2] == 1 && wire.messages[3] == 4);
  auto& pre = wire.stages[RGFX_COLOR_PRE_GAMMA];
  auto& rows = wire.stages[RGFX_COLOR_MATRIX];
  auto& post = wire.stages[RGFX_COLOR_POST_GAMMA];
  assert(pre.size() == 256 && post.size() == 1024 && rows.size() == 3);
  for (int i = 0; i < 3; ++i) {
    assert(value(rows[i].x) == tint[3 * i] && value(rows[i].y) == tint[3 * i + 1]);
    assert(value(rows[i].z) == tint[3 * i + 2] && rows[i].w == 0);
  }
  for (int i = 0; i <= 65535; ++i) {
    double x = i / 65535.0;
    double linear = x <= 0.04045 ? x / 12.92 : std::pow((x + 0.055) / 1.055, 2.4);
    double srgb = x <= 0.0031308 ? x * 12.92 : 1.055 * std::pow(x, 1.0 / 2.4) - 0.055;
    assert(std::abs(gamma(pre, x) - linear) < 0.000006);
    assert(std::abs(gamma(post, x) - srgb) * 255 < 0.07);
  }
  assert(stage(tint));
  tint[8] = 0.62f;
  assert(stage(tint) && value(rows[2].z) == tint[8]);
  assert(wire.messages[1] == 1 && wire.messages[2] == 2 && wire.messages[3] == 4);
  assert(!stage(neutral) && pre.empty() && rows.empty() && post.empty());
  assert(stage(tint) && !stage(nullptr) && pre.empty() && rows.empty() && post.empty());
  assert(stage(tint));
  tint[2] = std::numeric_limits<float>::infinity();
  assert(!stage(tint) && pre.empty() && rows.empty() && post.empty());
  std::puts("panel colour: staging, sRGB curves, updates and reset passed");
}
