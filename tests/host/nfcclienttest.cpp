// SPDX-License-Identifier: GPL-3.0-or-later

// Exercise the same admission check used at exec and at /dev/idroid-nfc open.
#include <cstdio>
#include <cstring>
#include <string>
#include <sys/types.h>
#include <vector>

#include "../../kernel/panel_clients.h"

namespace {
using Values = std::vector<std::string>;
const char* image;
Values formats, identifiers;
int failures;

void check(const char* name, const char* path, bool expected) {
  image = path;
  char id[256] = {};
  const bool allowed = idroid::panel::nfc_client(path, id);
  if (allowed != expected || (allowed && (identifiers.size() != 1 || identifiers.front() != id))) {
    std::fprintf(stderr, "FAIL NFC client %s\n", name);
    ++failures;
  }
}
}  // namespace

namespace idroid::trap {
// Synthetic signature. Like codesign.cpp, return only complete NUL-terminated values.
int entitlement_strings(const char* path, const char* key, char* out, size_t cap) {
  if (std::strcmp(path, image)) return 0;
  const Values* values;
  if (!std::strcmp(key, "com.apple.developer.nfc.readersession.formats")) values = &formats;
  else if (!std::strcmp(key, "application-identifier")) values = &identifiers;
  else return 0;
  int count = 0;
  for (const auto& value : *values) {
    const size_t n = value.size() + 1;
    if (n > cap) break;
    std::memcpy(out, value.c_str(), n);
    out += n;
    cap -= n;
    ++count;
  }
  return count;
}
}  // namespace idroid::trap

int main() {
  constexpr char app[] = "/private/var/containers/Bundle/Application/UUID/Reader.app/Reader";
  formats = {"TAG"};
  identifiers = {"TEAM.com.example.Reader-1_test"};
  check("private path", app, true);
  check("short path", "/var/containers/Bundle/Application/UUID/Reader.app/Reader", true);
  check("daemon", "/usr/libexec/Reader", false);
  check("empty container", "/var/containers/Bundle/Application//Reader.app/Reader", false);
  check("bundle only", "/var/containers/Bundle/Application/UUID/Reader.app/", false);
  check("non-app", "/var/containers/Bundle/Application/UUID/Reader.appex/Reader", false);
  check("extension", "/var/containers/Bundle/Application/UUID/Reader.app/PlugIns/X.appex/X", false);

  formats.clear();
  check("missing format", app, false);
  formats = {"tag", "NDEFx"};
  check("format must match exactly", app, false);
  formats = {"OTHER", "NDEF"};
  check("legacy format later in list", app, true);
  identifiers.clear();
  check("missing identifier", app, false);
  identifiers = {"one", "two"};
  check("ambiguous identifier", app, false);
  identifiers = {""};
  check("empty identifier", app, false);
  identifiers = {"com.example.\nReader"};
  check("unsafe prompt text", app, false);
  identifiers = {std::string(255, 'x')};
  check("maximum caller length", app, true);
  identifiers = {std::string(256, 'x')};
  check("would truncate", app, false);
  if (failures) return 1;
  std::puts("nfcclienttest: ok");
  return 0;
}
