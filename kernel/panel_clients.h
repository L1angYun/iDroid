// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once
#include <cstring>
#include <string_view>

#include "trap.h"

namespace idroid::panel {
// The container UUID changes when fwprep stages a system app. A user-installed
// app can share its executable name, so also check the firmware app identifier.
inline bool motion_client(const char* path) {
  const std::string_view exe(path);
  const char* expected;
  if (exe.ends_with("/Compass.app/Compass")) expected = "com.apple.compass";
  else return false;
  char identifier[64];
  return trap::entitlement(path, "application-identifier", identifier, sizeof identifier) &&
         std::string_view(identifier) == expected;
}

// Only an installed iPhone app's main executable, never an extension, system
// service or arbitrary helper inside its bundle. Check again on open using
// the current image. Android still asks the user for each reader session.
inline bool nfc_client(const char* path, char (&identifier)[256]) {
  std::string_view exe(path);
  if (exe.starts_with("/private/")) exe.remove_prefix(8);
  constexpr std::string_view base = "/var/containers/Bundle/Application/";
  if (!exe.starts_with(base)) return false;
  exe.remove_prefix(base.size());
  const auto container = exe.find('/');
  if (!container || container == exe.npos) return false;
  exe.remove_prefix(container + 1);
  const auto slash = exe.find('/');
  if (slash == exe.npos || !exe.substr(0, slash).ends_with(".app") ||
      slash + 1 == exe.size() || exe.find('/', slash + 1) != exe.npos) return false;

  char formats[128];
  int count = trap::entitlement_strings(path, "com.apple.developer.nfc.readersession.formats",
                                        formats, sizeof formats);
  for (const char* p = formats; count > 0; --count, p += strlen(p) + 1) {
    if (strcmp(p, "TAG") && strcmp(p, "NDEF")) continue;
    if (trap::entitlement_strings(path, "application-identifier", identifier, sizeof identifier) != 1)
      return false;
    std::string_view id(identifier);
    return !id.empty() && id.find_first_not_of(
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789._-") == id.npos;
  }
  return false;
}
}  // namespace idroid::panel
