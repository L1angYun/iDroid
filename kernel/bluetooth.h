// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <atomic>
#include <cstring>

namespace idroid::bluetooth {

// Set once before launchd, only for a boot with the optional Bluetooth link.
inline const char* socket_path = nullptr;
inline std::atomic<bool> wireless_iap{false};
inline bool daemon(const char* path) { return !strcmp(path, "/usr/sbin/bluetoothd"); }

// main checks the installed machine before any --device-model override. The
// build stays unchanged, so IOKit can still choose the same radio at boot.
struct Module {
  const char* machine;
  const char* build;
  unsigned chip;
  const char* product;
};

inline const Module* module_for_build(const char* build) {
  // AppleOLYHAL HWIdentifiers. Both images carry the C2 USI variant.
  static constexpr Module modules[] = {
      {"iPhone14,7", "24B156", 0x4387, "Koa"},
      {"iPhone17,1", "24C101", 0x4399, "Cephalotus"},
  };
  for (const auto& m : modules)
    if (!strcmp(build, m.build)) return &m;
  return nullptr;
}

bool supported(const char* machine, const char* build, const char* socket);

// bluetoothd's VIRT transport on 24B156 opens two paths derived from this
// prefix. See the transport observations in tiann/iDroid#1684.
inline constexpr char kTransport[] = "BT_HCI_TRANSPORT=VIRT:VIRT:/dev/idroid-hci";
inline constexpr char kCommands[] = "/dev/idroid-hci-in";
inline constexpr char kEvents[] = "/dev/idroid-hci-out";

int open_endpoint(bool commands, int flags);

}  // namespace idroid::bluetooth
