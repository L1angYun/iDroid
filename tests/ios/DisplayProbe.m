// SPDX-License-Identifier: GPL-3.0-or-later
// Temporary diagnostic for the iDroid guest. Compare a default display link
// with an explicit request for the main screen's maximum rate. No drawing,
// UI changes, application data or touch information are collected.
#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static const char *const trigger = "/private/var/idroid/display-probe.start";
static const char *const report = "/private/var/idroid/display-probe.log";

#ifdef IDROID_CI_AVAILABILITY
#import <LocalAuthentication/LocalAuthentication.h>

// Only in the disposable CI boot. Ask whether the policy is usable, never
// evaluate it or request camera access. A stalled daemon must not block UI.
static void availability(void) {
    const char *profile = getenv("IDROID_PROBE_PROFILE");
    if (!profile || strcmp(profile, "paired")) return;
    dispatch_group_t group = dispatch_group_create();
    dispatch_group_async(group, dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{
        // Keep the first two biometric samples comparable to previous runs.
        // The general policy can report no passcode even when biometric-only
        // reports a sensor type and no enrolled face. Neither UI nor secrets
        // are involved in these capability queries.
        for (unsigned sample = 0; sample < 4; ++sample) {
            @autoreleasepool {
                const BOOL owner = sample >= 2;
                const LAPolicy policy = owner ? LAPolicyDeviceOwnerAuthentication
                                              : LAPolicyDeviceOwnerAuthenticationWithBiometrics;
                double start = CACurrentMediaTime();
                LAContext *context = [LAContext new];
                NSError *error = nil;
                BOOL available = [context canEvaluatePolicy:policy error:&error];
                NSInteger type = context.biometryType;
                double ms = (CACurrentMediaTime() - start) * 1000;
                const char *reason = "other";
                if (available) reason = "available";
                else if ([error.domain isEqualToString:LAErrorDomain]) {
                    if (error.code == LAErrorBiometryNotEnrolled) reason = "not-enrolled";
                    else if (error.code == LAErrorBiometryNotAvailable) reason = "unavailable";
                    else if (error.code == LAErrorPasscodeNotSet) reason = "no-passcode";
                }
                FILE *file = fopen(report, "a");
                if (!file) return;
                fprintf(file, "availability=%u available=%d type=%ld code=%ld ms=%.1f face_id=%d reason=%s policy=%s\n",
                        1 + sample % 2, (int)available, (long)type, (long)error.code, ms,
                        (int)(type == LABiometryTypeFaceID), reason, owner ? "owner" : "biometric");
                fclose(file);
            }
        }
    });
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY, 0), ^{
        long expired = dispatch_group_wait(group, dispatch_time(DISPATCH_TIME_NOW, 25 * NSEC_PER_SEC));
        FILE *file = fopen(report, "a");
        if (!file) return;
        if (expired) fputs("availability=timeout\n", file);
        fputs("availability=done\n", file);
        fclose(file);
    });
}
#endif

// Limit diagnostics to scalar display attributes available on this OS.
static void timing(FILE *file) {
    UIScreen *screen = UIScreen.mainScreen;
    fprintf(file, "screen_max=%ld scale=%.1f\n", (long)screen.maximumFramesPerSecond, screen.scale);
    Class cls = NSClassFromString(@"CADisplay");
    SEL main = NSSelectorFromString(@"mainDisplay");
    if (![cls respondsToSelector:main]) return;
    id (*get)(id, SEL) = (void *)[cls methodForSelector:main];
    id display = get(cls, main);
    for (NSString *key in @[@"heartbeatRate", @"hardwareRefreshRate", @"minimumFrameDuration", @"maximumFrameDuration",
             @"minimumRefreshInterval", @"maximumRefreshInterval", @"refreshRate",
             @"maximumRefreshRate", @"preferredFrameRate", @"allowsVariableRefreshRate"]) {
        if (![display respondsToSelector:NSSelectorFromString(key)]) continue;
        @try {
            id value = [display valueForKey:key];
            if ([value isKindOfClass:NSNumber.class])
                fprintf(file, "display_%s=%.9g\n", key.UTF8String, [value doubleValue]);
        } @catch (NSException *exception) {
            // Some attributes have no KVC accessor.
        }
    }
    for (NSString *key in @[@"currentMode", @"preferredMode"]) {
        if (![display respondsToSelector:NSSelectorFromString(key)]) continue;
        @try {
            id mode = [display valueForKey:key];
            id rate = [mode valueForKey:@"refreshRate"];
            if ([rate isKindOfClass:NSNumber.class])
                fprintf(file, "display_%s=%.9g\n", key.UTF8String, [rate doubleValue]);
        } @catch (NSException *exception) {
            // A built-in panel may not advertise a selectable mode.
        }
    }
}

@interface IDDisplayProbe : NSObject
@property(nonatomic, strong) CADisplayLink *link;
@property(nonatomic) double started;
@property(nonatomic) unsigned count;
@property(nonatomic) unsigned phase;
@property(nonatomic) unsigned polls;
@end

@implementation IDDisplayProbe
- (void)record:(CADisplayLink *)link {
    double now = CACurrentMediaTime();
    if (!self.count) self.started = now;
    self.count++;
    if (now - self.started < 1.0) return;
    FILE *file = fopen(report, "a");
    if (file) {
        fprintf(file, "request=%s max=%ld interval=%.3fms target=%.3fms actual=%.1f/s\n",
                self.phase < 3 ? "default" : "peak", (long)UIScreen.mainScreen.maximumFramesPerSecond,
                1000 * link.duration, 1000 * (link.targetTimestamp - link.timestamp),
                (self.count - 1) / (now - self.started));
        fclose(file);
    }
    self.count = 0;
    self.phase++;
#ifdef IDROID_CI_AVAILABILITY
    if (self.phase == 4) availability();
#endif
    if (self.phase == 3) {
        const char *rate = getenv("IDROID_PROBE_PANEL_HZ");
        if (!rate) rate = getenv("CA_HEARTBEAT_RATE");
        float hz = rate ? (float)atoi(rate) : (float)UIScreen.mainScreen.maximumFramesPerSecond;
        if (hz >= 10 && hz <= 240) link.preferredFrameRateRange = CAFrameRateRangeMake(hz, hz, hz);
    }
    if (self.phase == 15) {
        [link invalidate];
        self.link = nil;
    }
}
- (void)poll {
    if (unlink(trigger) != 0) {
        if (++_polls < 600)
            dispatch_after(dispatch_time(DISPATCH_TIME_NOW, NSEC_PER_SEC), dispatch_get_main_queue(), ^{ [self poll]; });
        return;
    }
    FILE *file = fopen(report, "a");
    if (file) {
        const char *rate = getenv("CA_HEARTBEAT_RATE");
        NSProcessInfo *info = NSProcessInfo.processInfo;
        fprintf(file, "heartbeat=%d lowPower=%d thermal=%ld optIn=%d\n",
                rate ? atoi(rate) : 0, (int)info.lowPowerModeEnabled, (long)info.thermalState,
                (int)[NSBundle.mainBundle.infoDictionary[@"CADisableMinimumFrameDurationOnPhone"] boolValue]);
        timing(file);
        fclose(file);
    }
    self.link = [CADisplayLink displayLinkWithTarget:self selector:@selector(record:)];
    [self.link addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
    dispatch_after(dispatch_time(DISPATCH_TIME_NOW, 25 * NSEC_PER_SEC), dispatch_get_main_queue(), ^{
        [self.link invalidate];
        self.link = nil;
    });
}
@end

__attribute__((constructor)) static void startProbe(void) {
    dispatch_async(dispatch_get_main_queue(), ^{
        if (![NSBundle.mainBundle.bundleIdentifier isEqualToString:@"com.apple.springboard"]) return;
        FILE *file = fopen(report, "w");
        if (!file) return;
        fputs("ready\n", file);
        fclose(file);
        [[IDDisplayProbe new] poll];
    });
}
