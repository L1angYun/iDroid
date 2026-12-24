// SPDX-License-Identifier: GPL-3.0-or-later
// Same wire records as tests/android/NfcProtocolTest.java.
#include <assert.h>
#include <stdio.h>
#include <string.h>
#ifdef _WIN32
#include <fcntl.h>
#include <io.h>
#endif
#include "../../guest/panel/NfcFrame.h"

int main(void) {
  static const uint8_t stream[] = {
    0,0,0,0, 0,0,0,6, 0xd1,1,2,'U',4,'x',
    0,1,0,0, 0,1,0,1, 0xff,0xff,0xff,0xfb,
    0xff,0xff,0xff,0xfc, 0xff,0xff,0xff,0xfd,
    0xff,0xff,0xff,0xfe, 0xff,0xff,0xff,0xff, 0,0,1,
  };
  int pair[2];
#ifdef _WIN32
  assert(_pipe(pair, 512, _O_BINARY) == 0);
#else
  assert(pipe(pair) == 0);
#endif
  assert(write(pair[1], stream, sizeof stream) == sizeof stream);
  close(pair[1]);
  int fd = pair[0];
  assert(nfc_frame(fd) == 0);
  assert(nfc_frame(fd) == 6);
  uint8_t data[6];
  assert(nfc_read(fd, data, sizeof data) && !memcmp(data, stream + 8, sizeof data));
  assert(nfc_frame(fd) == NfcMaxMessage);
  assert(nfc_frame(fd) == NfcDisconnected);  // too large
  assert(nfc_frame(fd) == NfcDisconnected);  // unrecognized status
  assert(nfc_frame(fd) == NfcBusy);
  assert(nfc_frame(fd) == NfcTimeout);
  assert(nfc_frame(fd) == NfcCancel);
  assert(nfc_frame(fd) == NfcOffline);
  assert(nfc_frame(fd) == NfcDisconnected);  // truncated
  assert(!nfc_read(fd, data, sizeof data));  // EOF
  close(fd);
  puts("NFC reader frames passed");
  return 0;
}
