// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include "log.h"
#include <atomic>
#include <chrono>
#include <string_view>

// Optional, coarse service diagnostics. Never print matching dictionaries,
// method arguments, credentials, camera data or authentication decisions.
namespace idroid::availability {

inline const char* actor = nullptr;
inline std::atomic<unsigned> seen{0};
using Clock = std::chrono::steady_clock;
inline Clock::time_point started;

// Called at exec, before the guest starts threads. Only fixed labels leave here.
inline void start(std::string_view program) {
  actor = nullptr;
  if (!log_on(Log::kAvailability)) return;
  for (const char* known : {"Preferences", "coreauthd", "biometrickitd", "cameracaptured"}) {
    if (program == known) {
      actor = known;
      seen.store(0, std::memory_order_relaxed);
      started = Clock::now();
      logf("availability: %s start", actor);
      break;
    }
  }
}

inline void match(std::string_view provider, bool found) {
  if (!actor || !log_on(Log::kAvailability)) return;
  // One observation per result per service per process. A match only means
  // IOKit returned a registry entry. It says nothing about enrollment.
  unsigned bit = found ? 1 : 2;
  for (const char* name : {"Pearl", "Biometric", "TrueDepth", "AppleCredentialManager", "AppleKeyStore"}) {
    if (provider.find(name) != std::string_view::npos) {
      if (!(seen.fetch_or(bit, std::memory_order_relaxed) & bit)) {
        auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started);
        logf("availability: %s %s %s +%lldms", actor, name, found ? "present" : "absent",
             static_cast<long long>(ms.count()));
      }
      return;
    }
    bit <<= 2;
  }
}

inline void front_request() {
  if (actor && log_on(Log::kAvailability) && std::string_view(actor) == "cameracaptured") {
    auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(Clock::now() - started);
    logf("availability: cameracaptured front-request +%lldms", static_cast<long long>(ms.count()));
  }
}

}  // namespace idroid::availability
