// SPDX-License-Identifier: GPL-3.0-or-later
// The public Core NFC NDEF reader surface (developer.apple.com/documentation/corenfc).
// Keep Core NFC's real session, message parser and payload types. Only NDEF
// readers in eligible phone apps get this adapter. No NFCTagReaderSession,
// payment credentials, writes or access to a secure element.
#import <CoreNFC/CoreNFC.h>
#import <UIKit/UIKit.h>
#import <objc/runtime.h>
#include <fcntl.h>
#include <sys/socket.h>
#include "NfcFrame.h"

static NSError *readerError(NSInteger code) {
  return [NSError errorWithDomain:NFCErrorDomain code:code userInfo:nil];
}

static NSInteger failure(int status) {
  switch (status) {
    case NfcOffline: return NFCReaderErrorUnsupportedFeature;
    case NfcCancel: return NFCReaderSessionInvalidationErrorUserCanceled;
    case NfcTimeout: return NFCReaderSessionInvalidationErrorSessionTimeout;
    case NfcBusy: return NFCReaderSessionInvalidationErrorSystemIsBusy;
    default: return NFCReaderSessionInvalidationErrorSessionTerminatedUnexpectedly;
  }
}

static BOOL usageDeclared(void) {
  id value = [NSBundle.mainBundle objectForInfoDictionaryKey:@"NFCReaderUsageDescription"];
  return [value isKindOfClass:NSString.class] && [value length] > 0;
}

// Never bring up a consent sheet or turn on the radio for a capability check.
static BOOL available(void) {
  if (!usageDeclared()) return NO;
  int fd = open("/dev/idroid-nfc-probe", O_RDONLY | O_CLOEXEC);
  if (fd < 0) return NO;
  struct timeval wait = {0, 300000};
  BOOL ok = setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait) == 0 && nfc_frame(fd) == 0;
  close(fd);
  return ok;
}

@class IDNdefTag;
@interface IDNdefReader : NSObject
@property(nonatomic, weak) NFCNDEFReaderSession *session;
@property(nonatomic, weak) id<NFCNDEFReaderSessionDelegate> delegate;
@property(nonatomic, strong) dispatch_queue_t callbacks;
@property(nonatomic) BOOL single;
@property(atomic) BOOL ready;
@property(atomic, strong) IDNdefTag *current;
- (void)start;
- (void)finish:(NSInteger)reason;
@end

// A tag is a read-only snapshot of the discovery. Restarting polling or
// ending the session retires it. It cannot be archived into a usable handle.
@interface IDNdefTag : NSObject <NFCNDEFTag>
@property(nonatomic, weak) IDNdefReader *reader;
@property(nonatomic, strong) NFCNDEFMessage *message;
@property(nonatomic, strong) dispatch_queue_t callbacks;
@property(atomic) BOOL connected;
@end

@implementation IDNdefTag
+ (BOOL)supportsSecureCoding { return YES; }
- (instancetype)initWithCoder:(NSCoder *)coder { return nil; }
- (void)encodeWithCoder:(NSCoder *)coder {}
- (id)copyWithZone:(NSZone *)zone { return self; }
- (BOOL)isAvailable { return self.reader.ready && self.reader.current == self; }
- (BOOL)available { return [self isAvailable]; }
- (NSError *)check {
  return [self isAvailable] && self.connected ? nil : readerError(NFCReaderTransceiveErrorTagConnectionLost);
}
- (void)queryNDEFStatusWithCompletionHandler:(void (^)(NFCNDEFStatus, NSUInteger, NSError *))done {
  dispatch_async(self.callbacks, ^{
    NSError *error = [self check];
    done(error ? NFCNDEFStatusNotSupported : NFCNDEFStatusReadOnly, error ? 0 : self.message.length, error);
  });
}
- (void)readNDEFWithCompletionHandler:(void (^)(NFCNDEFMessage *, NSError *))done {
  dispatch_async(self.callbacks, ^{
    NSError *error = [self check];
    done(error ? nil : self.message, error);
    if (!error && self.reader.single) [self.reader finish:NFCReaderSessionInvalidationErrorFirstNDEFTagRead];
  });
}
- (void)writeNDEF:(NFCNDEFMessage *)message completionHandler:(void (^)(NSError *))done {
  dispatch_async(self.callbacks, ^{ done(readerError(NFCReaderErrorUnsupportedFeature)); });
}
- (void)writeLockWithCompletionHandler:(void (^)(NSError *))done {
  dispatch_async(self.callbacks, ^{ done(readerError(NFCReaderErrorUnsupportedFeature)); });
}
@end

@implementation IDNdefReader {
  BOOL started, ended;
  int stream;
}

- (instancetype)init {
  if ((self = [super init])) stream = -1;
  return self;
}

- (void)leaving:(NSNotification *)note {
  [self finish:NFCReaderSessionInvalidationErrorUserCanceled];
}

// The worker owns close. shutdown wakes a blocked read without reusing its fd.
- (void)finish:(NSInteger)reason {
  @synchronized (self) {
    if (ended) return;
    ended = YES;
    self.ready = NO;
    self.current = nil;
    if (stream >= 0) shutdown(stream, SHUT_RDWR);
    [NSNotificationCenter.defaultCenter removeObserver:self];
  }
  NFCNDEFReaderSession *session = self.session;
  dispatch_async(self.callbacks, ^{
    if (session) [self.delegate readerSession:session didInvalidateWithError:readerError(reason)];
  });
}

- (void)deliver:(NFCNDEFMessage *)message {
  NFCNDEFReaderSession *session = self.session;
  id<NFCNDEFReaderSessionDelegate> delegate = self.delegate;
  if (!self.ready || !session || !delegate || self.current) return;
  if ([delegate respondsToSelector:@selector(readerSession:didDetectTags:)]) {
    IDNdefTag *tag = [IDNdefTag new];
    tag.reader = self;
    tag.callbacks = self.callbacks;
    tag.message = message;
    self.current = tag;
    [delegate readerSession:session didDetectTags:@[tag]];
  } else {
    [delegate readerSession:session didDetectNDEFs:@[message]];
    if (self.single) [self finish:NFCReaderSessionInvalidationErrorFirstNDEFTagRead];
  }
}

- (void)listen:(NFCNDEFReaderSession *)session {
  @synchronized (self) {
    if (ended) return;
    stream = open("/dev/idroid-nfc", O_RDONLY | O_CLOEXEC);
  }
  int fd = stream;
  if (fd < 0) {
    [self finish:NFCReaderErrorUnsupportedFeature];
    return;
  }
  struct timeval wait = {65, 0};
  int size = setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &wait, sizeof wait) ? NfcDisconnected : nfc_frame(fd);
  if (size == 0) {
    dispatch_sync(self.callbacks, ^{
      @synchronized (self) {
        if (self->ended) return;
        self.ready = YES;
      }
      id<NFCNDEFReaderSessionDelegate> delegate = self.delegate;
      if ([delegate respondsToSelector:@selector(readerSessionDidBecomeActive:)])
        [delegate readerSessionDidBecomeActive:session];
    });
    while (self.ready && (size = nfc_frame(fd)) > 0) {
      @autoreleasepool {
        NSMutableData *data = [NSMutableData dataWithLength:(NSUInteger)size];
        if (!nfc_read(fd, data.mutableBytes, data.length)) break;
        NFCNDEFMessage *message = [NFCNDEFMessage ndefMessageWithData:data];
        if (!message) break;
        dispatch_sync(self.callbacks, ^{ [self deliver:message]; });
      }
    }
  }
  @synchronized (self) {
    stream = -1;
    close(fd);
  }
  [self finish:failure(size)];
}

- (void)start {
  NFCNDEFReaderSession *session = self.session;
  dispatch_async(dispatch_get_main_queue(), ^{
    @synchronized (self) {
      if (self->started || self->ended) return;
      self->started = YES;
      [NSNotificationCenter.defaultCenter addObserver:self selector:@selector(leaving:)
          name:UIApplicationWillResignActiveNotification object:nil];
    }
    if (!usageDeclared() || UIApplication.sharedApplication.applicationState != UIApplicationStateActive) {
      [self finish:NFCReaderErrorSecurityViolation];
      return;
    }
    dispatch_async(dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0), ^{ [self listen:session]; });
  });
}
@end

static char stateKey;
static IDNdefReader *reader(id session) {
  return objc_getAssociatedObject(session, &stateKey);
}

// Exchange only the designated initializer, retaining its ARC method family.
// The framework initializes its own ivars, including the alert message.
@implementation NFCNDEFReaderSession (IDNdef)
- (instancetype)initIDNdefWithDelegate:(id<NFCNDEFReaderSessionDelegate>)delegate
    queue:(dispatch_queue_t)queue invalidateAfterFirstRead:(BOOL)single {
  self = [self initIDNdefWithDelegate:delegate queue:queue invalidateAfterFirstRead:single];
  if (self) {
    IDNdefReader *state = [IDNdefReader new];
    state.session = self;
    state.delegate = delegate;
    state.single = single;
    state.callbacks = dispatch_queue_create_with_target("dev.idroid.ndef", DISPATCH_QUEUE_SERIAL,
        queue ?: dispatch_get_global_queue(QOS_CLASS_USER_INITIATED, 0));
    objc_setAssociatedObject(self, &stateKey, state, OBJC_ASSOCIATION_RETAIN_NONATOMIC);
  }
  return self;
}
@end

static void replace(Class cls, SEL selector, id block) {
  Method method = class_getInstanceMethod(cls, selector);
  if (method) class_replaceMethod(cls, selector, imp_implementationWithBlock(block), method_getTypeEncoding(method));
}

__attribute__((constructor)) static void installNdef(void) {
  @autoreleasepool {
    Class cls = NFCNDEFReaderSession.class;
    Method original = class_getInstanceMethod(cls, @selector(initWithDelegate:queue:invalidateAfterFirstRead:));
    Method adapter = class_getInstanceMethod(cls, @selector(initIDNdefWithDelegate:queue:invalidateAfterFirstRead:));
    if (!original || !adapter) return;
    method_exchangeImplementations(original, adapter);
    replace(object_getClass(cls), @selector(readingAvailable), ^BOOL(id s) { return available(); });
    replace(cls, @selector(isReady), ^BOOL(id s) { return reader(s).ready; });
    replace(cls, @selector(beginSession), ^(id s) { [reader(s) start]; });
    replace(cls, @selector(restartPolling), ^(id s) { reader(s).current = nil; });
    replace(cls, @selector(invalidateSession), ^(id s) { [reader(s) finish:failure(NfcCancel)]; });
    replace(cls, @selector(invalidateSessionWithErrorMessage:), ^(id s, NSString *message) {
      [reader(s) finish:failure(NfcCancel)];
    });
    replace(cls, @selector(connectToTag:completionHandler:), ^(id s, id tag, void (^done)(NSError *)) {
      IDNdefReader *state = reader(s);
      if (!state) return;
      dispatch_async(state.callbacks, ^{
        IDNdefTag *current = state.current;
        if (!current || current != tag || !state.ready)
          done(readerError(NFCReaderTransceiveErrorTagConnectionLost));
        else {
          current.connected = YES;
          done(nil);
        }
      });
    });
  }
}
