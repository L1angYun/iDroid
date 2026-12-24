// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <errno.h>
#include <stddef.h>
#include <stdint.h>
#include <unistd.h>

// NfcLink writes signed big-endian lengths. Zero acknowledges a probe or starts
// a reader session. A positive frame is one complete NFC Forum NDEF message.
enum { NfcOffline = -1, NfcCancel = -2, NfcTimeout = -3, NfcBusy = -4,
       NfcDisconnected = -5, NfcMaxMessage = 65536 };

static inline int nfc_read(int fd, void *buffer, size_t length) {
  uint8_t *p = (uint8_t *)buffer;
  while (length) {
    ssize_t n = read(fd, p, length);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return 0;
    p += n;
    length -= n;
  }
  return 1;
}

static inline int nfc_frame(int fd) {
  uint8_t b[4];
  if (!nfc_read(fd, b, sizeof b)) return NfcDisconnected;
  int32_t size = (int32_t)(((uint32_t)b[0] << 24) | (b[1] << 16) | (b[2] << 8) | b[3]);
  return size >= NfcBusy && size <= NfcMaxMessage ? size : NfcDisconnected;
}
