// SPDX-License-Identifier: GPL-3.0-or-later
// Check the built-in virtual panel through the guest framebuffer framework.
#include <CoreFoundation/CFArray.h>
#include <CoreFoundation/CFDictionary.h>
#include <CoreFoundation/CFNumber.h>
#include <CoreFoundation/CFString.h>
#include <dlfcn.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static bool number(CFDictionaryRef dict, CFStringRef key, int64_t expected) {
  CFTypeRef field = CFDictionaryGetValue(dict, key);
  int64_t value = -1;
  bool valid = field && CFGetTypeID(field) == CFNumberGetTypeID() &&
               CFNumberGetValue((CFNumberRef)field, kCFNumberSInt64Type, &value);
  if (valid && value == expected) return true;
  char label[64] = "?";
  CFStringGetCString(key, label, sizeof label, kCFStringEncodingUTF8);
  if (valid)
    fprintf(stderr, "%s: expected %lld, got %lld\n", label, (long long)expected, (long long)value);
  else
    fprintf(stderr, "%s: missing or invalid CFNumber\n", label);
  return false;
}

static bool timing(CFTypeRef modes, int expected, int hz) {
  if (modes && CFGetTypeID(modes) != CFArrayGetTypeID()) {
    fprintf(stderr, "TimingElements is not an array\n");
    return false;
  }
  CFIndex count = modes ? CFArrayGetCount((CFArrayRef)modes) : 0;
  if (count != expected) {
    fprintf(stderr, "TimingElements: expected %d, got %ld\n", expected, (long)count);
    return false;
  }
  if (!count) return true;
  CFTypeRef mode = CFArrayGetValueAtIndex((CFArrayRef)modes, 0);
  if (!mode || CFGetTypeID(mode) != CFDictionaryGetTypeID()) {
    fprintf(stderr, "TimingElements[0] is not a dictionary\n");
    return false;
  }
  for (int vertical = 0; vertical < 2; ++vertical) {
    CFStringRef key = vertical ? CFSTR("VerticalAttributes") : CFSTR("HorizontalAttributes");
    CFTypeRef axis = CFDictionaryGetValue((CFDictionaryRef)mode, key);
    if (!axis || CFGetTypeID(axis) != CFDictionaryGetTypeID() ||
        !number((CFDictionaryRef)axis, CFSTR("Active"), vertical ? 2608 : 1200) ||
        !number((CFDictionaryRef)axis, CFSTR("PreciseSyncRate"), (int64_t)hz << 16)) {
      fprintf(stderr, "Invalid %s timing attributes\n", vertical ? "vertical" : "horizontal");
      return false;
    }
  }
  return true;
}

int main(int argc, char** argv) {
  // Optional CI check for a 1200x2608 phone panel. The two flags are independent.
  const bool compare = argc == 4;
  if (argc > 2 && (!compare || (strcmp(argv[2], "0") && strcmp(argv[2], "1")) ||
                    (strcmp(argv[3], "0") && strcmp(argv[3], "1")))) {
    fprintf(stderr, "usage: mainpanel [Hz [mode:0|1 step:0|1]]\n");
    return 6;
  }
  const int hz = argc > 1 ? atoi(argv[1]) : 60;
  if (hz < 10 || hz > 240) {
    fprintf(stderr, "Expected a refresh rate of 10 to 240 Hz\n");
    return 6;
  }
  const int mode = compare && argv[2][0] == '1';
  const int step = compare && argv[3][0] == '1';
  // The public iPhone SDK does not always include IOKit headers and link stubs.
  void* io = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_LAZY | RTLD_LOCAL);
  void* lib = dlopen("/System/Library/PrivateFrameworks/IOMobileFramebuffer.framework/IOMobileFramebuffer", RTLD_LAZY);
  if (!io || !lib) {
    fprintf(stderr, "Cannot load %s\n", !io ? "IOKit" : "IOMobileFramebuffer");
    return 1;
  }
  CFMutableDictionaryRef (*matching)(const char*) = dlsym(io, "IOServiceMatching");
  mach_port_t (*find)(mach_port_t, CFDictionaryRef) = dlsym(io, "IOServiceGetMatchingService");
  CFTypeRef (*property)(mach_port_t, CFStringRef, CFAllocatorRef, uint32_t) =
      dlsym(io, "IORegistryEntryCreateCFProperty");
  kern_return_t (*release)(mach_port_t) = dlsym(io, "IOObjectRelease");
  int (*open_panel)(mach_port_t, task_t, unsigned, void**) = dlsym(lib, "IOMobileFramebufferOpen");
  int (*is_main)(void*, bool*) = dlsym(lib, "IOMobileFramebufferIsMainDisplay");
  if (!matching || !find || !property || !release || !open_panel || !is_main) {
    fprintf(stderr, "Missing IOKit or IOMobileFramebuffer entry point\n");
    return 2;
  }
  CFMutableDictionaryRef match = matching("IOMobileFramebufferShim");
  mach_port_t svc = match ? find(MACH_PORT_NULL, match) : MACH_PORT_NULL;
  void* screen = NULL;
  if (!svc || open_panel(svc, mach_task_self(), 0, &screen) || !screen) {
    fprintf(stderr, "Cannot %s IOMobileFramebufferShim\n", svc ? "open" : "find");
    if (svc) release(svc);
    return 3;
  }
  // Query what a real guest client sees, including OSSerialize/CF type conversion.
  CFTypeRef refresh = property(svc, CFSTR("IOMFBDisplayRefresh"), NULL, 0);
  CFTypeRef modes = compare ? property(svc, CFSTR("TimingElements"), NULL, 0) : NULL;
  release(svc);
  bool mode_ok = !compare || timing(modes, mode, hz);
  if (modes) CFRelease(modes);
  if (!refresh || CFGetTypeID(refresh) != CFDictionaryGetTypeID()) {
    fprintf(stderr, "Missing or invalid IOMFBDisplayRefresh dictionary\n");
    if (refresh) CFRelease(refresh);
    return 5;
  }
  const CFStringRef keys[] = {CFSTR("displayMinRefreshInterval"), CFSTR("displayMaxRefreshInterval"),
                             CFSTR("displayMinRefreshIntervalMachTime"), CFSTR("displayMaxRefreshIntervalMachTime"),
                             CFSTR("displayRefreshStep"), CFSTR("displayRefreshStepMachTime")};
  mach_timebase_info_data_t tb;
  if (mach_timebase_info(&tb) || !tb.numer || !tb.denom) {
    fprintf(stderr, "Invalid guest Mach timebase\n");
    CFRelease(refresh);
    return 7;
  }
  const int64_t ticks = (1000000000ull * tb.denom / tb.numer) / hz;
  const int64_t fixed = (1ull << 32) / hz;
  const int64_t expected[] = {fixed, fixed, ticks, ticks, step ? fixed : 0, step ? ticks : 0};
  bool refresh_ok = true;
  for (unsigned i = 0; i < sizeof keys / sizeof keys[0]; ++i)
    if (!number((CFDictionaryRef)refresh, keys[i], expected[i])) refresh_ok = false;
  CFRelease(refresh);
  if (!refresh_ok) return 8;
  if (!mode_ok) return 9;
  if (!compare) printf("display refresh: %d Hz, %lld guest ticks\n", hz, (long long)ticks);
  bool primary = false;
  int result = is_main(screen, &primary);
  if (!compare || result || !primary) printf("main display: result=%d primary=%d\n", result, (int)primary);
  if (result || !primary) return 4;
  if (compare)
    printf("mode=%d step=%d hz=%d ticks=%lld\n", mode, step, hz, (long long)ticks);
  else
    puts("done");
  return 0;
}
