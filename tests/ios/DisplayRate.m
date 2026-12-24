// SPDX-License-Identifier: GPL-3.0-or-later
// Two standalone test apps run the same animation with and without Apple's
// high frame rate opt-in. They do not change SpringBoard or any system setting.
#import <UIKit/UIKit.h>
#import <QuartzCore/QuartzCore.h>
#include <dispatch/dispatch.h>
#include <dlfcn.h>
#include <mach/mach.h>
#include <mach/mach_time.h>
#include <math.h>
#include <stdlib.h>

// Read back the guest-visible properties, including their units. An absent
// service, missing property or wrong value type is useful evidence too.
static NSString *framebuffer(void) {
    // IOKit headers and link stubs are not part of every iPhoneOS SDK.
    static void *io;
    static dispatch_once_t once;
    dispatch_once(&once, ^{
        io = dlopen("/System/Library/Frameworks/IOKit.framework/IOKit", RTLD_LAZY | RTLD_LOCAL);
    });
    if (!io) return @"IOKit unavailable";
    CFMutableDictionaryRef (*matching)(const char *) = dlsym(io, "IOServiceMatching");
    mach_port_t (*find)(mach_port_t, CFDictionaryRef) = dlsym(io, "IOServiceGetMatchingService");
    CFTypeRef (*readProperty)(mach_port_t, CFStringRef, CFAllocatorRef, uint32_t) =
            dlsym(io, "IORegistryEntryCreateCFProperty");
    kern_return_t (*releaseService)(mach_port_t) = dlsym(io, "IOObjectRelease");
    if (!matching || !find || !readProperty || !releaseService) return @"IOKit query unavailable";
    CFMutableDictionaryRef match = matching("IOMobileFramebufferShim");
    mach_port_t service = match ? find(MACH_PORT_NULL, match) : MACH_PORT_NULL;
    if (!service) return @"Framebuffer unavailable";
    id refresh = CFBridgingRelease(readProperty(service, CFSTR("IOMFBDisplayRefresh"), NULL, 0));
    id modes = CFBridgingRelease(readProperty(service, CFSTR("TimingElements"), NULL, 0));
    releaseService(service);
    if (![refresh isKindOfClass:NSDictionary.class]) return @"No refresh dictionary";
    mach_timebase_info_data_t tb;
    if (mach_timebase_info(&tb) || !tb.denom) return @"No Mach timebase";
    NSMutableString *result = [NSMutableString stringWithFormat:@"TimingElements %lu",
            [modes isKindOfClass:NSArray.class] ? (unsigned long)[(NSArray *)modes count] : 0ul];
    if ([modes isKindOfClass:NSArray.class] && [(NSArray *)modes count]) {
        id mode = [(NSArray *)modes firstObject];
        id axis = [mode isKindOfClass:NSDictionary.class] ? mode[@"VerticalAttributes"] : nil;
        id rate = [axis isKindOfClass:NSDictionary.class] ? axis[@"PreciseSyncRate"] : nil;
        if ([rate isKindOfClass:NSNumber.class])
            [result appendFormat:@" / %.2f Hz", [rate doubleValue] / 65536.0];
    }
    for (NSString *bound in @[@"Min", @"Max", @"Step"]) {
        NSString *key = [bound isEqualToString:@"Step"] ? @"displayRefreshStep"
                : [NSString stringWithFormat:@"display%@RefreshInterval", bound];
        id fixed = refresh[key], ticks = refresh[[key stringByAppendingString:@"MachTime"]];
        if (![fixed isKindOfClass:NSNumber.class] || ![ticks isKindOfClass:NSNumber.class]) {
            [result appendFormat:@"\n%@ interval unavailable", bound];
            continue;
        }
        [result appendFormat:@"\n%@ %.3f ms / %.3f ms (Mach)", bound,
                [fixed doubleValue] * 1000 / 4294967296.0,
                [ticks doubleValue] * tb.numer / tb.denom / 1e6];
    }
    return result;
}

static int compare(const void *a, const void *b) {
    double x = *(const double *)a, y = *(const double *)b;
    return (x > y) - (x < y);
}

@interface RateApp : UIResponder <UIApplicationDelegate>
@end
@implementation RateApp
@end

@interface RateScene : UIResponder <UIWindowSceneDelegate> {
    double began, first, last, intervals[1024];
    unsigned phase, count;
}
@property(nonatomic, strong) UIWindow *window;
@property(nonatomic, strong) UILabel *report;
@property(nonatomic, strong) UIView *marker;
@property(nonatomic, strong) CADisplayLink *link;
@property(nonatomic, strong) NSMutableString *text;
@end

@implementation RateScene
- (void)reportStatus:(NSString *)status {
    NSString *summary = [self.text stringByAppendingFormat:@"\n%@", status];
    NSURL *dir = [NSFileManager.defaultManager URLsForDirectory:NSDocumentDirectory
                                                      inDomains:NSUserDomainMask].firstObject;
    NSURL *url = [dir URLByAppendingPathComponent:@"Rate.txt"];
    if (!url || ![summary writeToURL:url atomically:YES encoding:NSUTF8StringEncoding error:nil]) {
        summary = [summary stringByAppendingString:@"\nReport file unavailable"];
    }
    self.report.text = summary;
}

- (void)scene:(UIScene *)scene willConnectToSession:(UISceneSession *)session
        options:(UISceneConnectionOptions *)options {
    self.window = [[UIWindow alloc] initWithWindowScene:(UIWindowScene *)scene];
    UIViewController *root = [UIViewController new];
    self.window.rootViewController = root;
    UIView *view = root.view;
    view.backgroundColor = UIColor.blackColor;
    self.marker = [[UIView alloc] initWithFrame:CGRectMake(0, 0, 24, 24)];
    self.marker.backgroundColor = UIColor.systemTealColor;
    [view addSubview:self.marker];
    UILabel *label = [UILabel new];
    label.translatesAutoresizingMaskIntoConstraints = NO;
    label.font = [UIFont monospacedSystemFontOfSize:14 weight:UIFontWeightRegular];
    label.numberOfLines = 0;
    label.adjustsFontSizeToFitWidth = YES;
    label.minimumScaleFactor = 0.7;
    label.textColor = UIColor.whiteColor;
    [view addSubview:label];
    UILayoutGuide *area = view.safeAreaLayoutGuide;
    [NSLayoutConstraint activateConstraints:@[
        [label.topAnchor constraintEqualToAnchor:area.topAnchor constant:56],
        [label.leadingAnchor constraintEqualToAnchor:area.leadingAnchor constant:16],
        [label.trailingAnchor constraintEqualToAnchor:area.trailingAnchor constant:-16],
        [label.bottomAnchor constraintLessThanOrEqualToAnchor:area.bottomAnchor constant:-8]
    ]];
    self.report = label;
    [self.window makeKeyAndVisible];
}

- (void)sceneDidBecomeActive:(UIScene *)scene {
    [self.link invalidate];
    NSDictionary *info = NSBundle.mainBundle.infoDictionary;
    const char *rate = getenv("CA_HEARTBEAT_RATE");
    self.text = [NSMutableString stringWithFormat:@"%@  optIn=%d  heartbeat=%d\n%@\n",
            info[@"CFBundleName"], (int)[info[@"CADisableMinimumFrameDurationOnPhone"] boolValue],
            rate ? atoi(rate) : 0, framebuffer()];
    [self reportStatus:@"Measuring default…"];
    began = first = last = 0;
    phase = count = 0;
    self.link = [CADisplayLink displayLinkWithTarget:self selector:@selector(tick:)];
    [self.link addToRunLoop:NSRunLoop.mainRunLoop forMode:NSRunLoopCommonModes];
}

- (void)sceneWillResignActive:(UIScene *)scene {
    [self.link invalidate];
    self.link = nil;
}

- (void)tick:(CADisplayLink *)link {
    static const int hz[] = {0, 60, 120};
    double now = CACurrentMediaTime();
    if (!began) began = now;
    // Change real content on every callback so the server never sees an idle layer.
    UIView *view = self.marker.superview;
    CGFloat x = 1 - fabs(fmod(now - began, 2.0) - 1);
    self.marker.center = CGPointMake(16 + x * (view.bounds.size.width - 32), view.safeAreaInsets.top + 24);
    if (now - began < 0.5) return; // allow the new request to settle
    if (!first) { first = last = now; return; }
    intervals[count++] = (now - last) * 1000;
    last = now;
    if (now - first < 3 && count < sizeof intervals / sizeof intervals[0]) return;
    qsort(intervals, count, sizeof intervals[0], compare);
    NSProcessInfo *process = NSProcessInfo.processInfo;
    NSArray<NSString *> *names = @[@"default", @"60 Hz", @"120 Hz"];
    [self.text appendFormat:@"\n%@  %.1f/s  max=%ld\nlink %.2f  target %.2f ms\np50 %.2f  p95 %.2f ms\n"
                             @"lowPower=%d  thermal=%ld\n",
            names[phase], count / (now - first), (long)self.window.windowScene.screen.maximumFramesPerSecond,
            1000 * link.duration, 1000 * (link.targetTimestamp - link.timestamp),
            intervals[(count - 1) / 2], intervals[(count * 95 - 1) / 100],
            (int)process.lowPowerModeEnabled, (long)process.thermalState];
    if (++phase == sizeof hz / sizeof hz[0]) {
        [link invalidate];
        self.link = nil;
        [self reportStatus:@"Done · reopen to repeat"];
        return;
    }
    [self reportStatus:[NSString stringWithFormat:@"Measuring %@…", names[phase]]];
    link.preferredFrameRateRange = CAFrameRateRangeMake(hz[phase], hz[phase], hz[phase]);
    began = first = last = 0;
    count = 0;
}
@end

int main(int argc, char **argv) {
    @autoreleasepool { return UIApplicationMain(argc, argv, nil, NSStringFromClass(RateApp.class)); }
}
