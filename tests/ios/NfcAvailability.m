// SPDX-License-Identifier: GPL-3.0-or-later
// Independent Core NFC client for a device smoke test. It never starts a scan.
#import <CoreNFC/CoreNFC.h>
#import <Foundation/Foundation.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>

int main(int argc, char **argv) {
    // ikernel launches command-line tests directly. Re-exec once through the
    // normal guest exec path so the same rules apply as for installed apps.
    if (argc == 1) {
        execl(argv[0], argv[0], "--check", (char *)NULL);
        perror("exec");
        return 2;
    }
    if (argc != 2 || strcmp(argv[1], "--check")) return 2;
    @autoreleasepool {
        NSString *identifier = NSBundle.mainBundle.bundleIdentifier;
        if (![identifier isEqualToString:@"org.example.NfcAvailability"]) return 2;
        BOOL available = NFCNDEFReaderSession.readingAvailable;
        printf("%s: readingAvailable=%s\n", identifier.UTF8String, available ? "yes" : "no");
        return available ? 0 : 1;
    }
}
