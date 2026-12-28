// Executed as a separate Foundation test command, never linked into the host.
#import "../PHLynxStorage.h"
#import <Foundation/Foundation.h>
// Keep test failures free of keys and payloads, including assertion text.
#define CHECK(...) do { if (!(__VA_ARGS__)) { \
    fprintf(stderr, "Storage fixture failed at line %d\n", __LINE__); abort(); \
  } } while (0)

static NSString *repeat(NSString *unit, NSUInteger count) {
  return [@"" stringByPaddingToLength:unit.length*count withString:unit startingAtIndex:0];
}

static NSDictionary *call(PHLynxStorage *store, NSString *method, NSArray *arguments, NSString *code = nil) {
  NSDictionary *reply = [store invoke:method arguments:arguments];
  BOOL valid = code ? [reply[@"ok"] isEqual:@NO] && [reply[@"error"][@"code"] isEqual:code]
                    : [reply[@"ok"] isEqual:@YES];
  if (!valid) {
    fprintf(stderr,"unexpected status for %s: %s\n",method.UTF8String,
            [reply[@"error"][@"code"] UTF8String] ?: "success");
    abort();
  }
  return reply;
}

static void run(NSURL *root) {
  NSString *a = repeat(@"a",64), *b = repeat(@"0b",32);
  auto session = ^PHLynxStorage *(NSString *app, NSString *owner) {
    return [[PHLynxStorage alloc] initWithRoot:root appID:app owner:owner];
  };
  for (NSString *owner in @[@"", @"guest", repeat(@"A",64),repeat(@"/",64),repeat(@"0",63)]) {
    call(session(@"bililite",owner),@"storageInfo",@[],@"not_declared");
  }
  call(session(@"ice-x",a),@"storageInfo",@[],@"not_declared");
  call(session(@"../unknown",a),@"storageInfo",@[],@"not_declared");
  CHECK(![NSFileManager.defaultManager fileExistsAtPath:root.path]);

  PHLynxStorage *s = session(@"bililite",a);
  call(s,@"raw",@[],@"unavailable");
  call(s,@"storageGet",@[],@"invalid_key");
  call(s,@"storageClear",@[@"extra"],@"invalid_argument");
  call(s,@"storageSet",@[@"k"],@"invalid_value");
  call(s,@"storageSet",@[@"k",NSNull.null],@"invalid_value");
  for (id bad in @[@"",@1,@"a\nb",@"x\x7f",repeat(@"a",129),repeat(@"🐱",65)]) {
    call(s,@"storageSet",@[bad,@"v"],@"invalid_key");
  }
  CHECK([call(s,@"storageGet",@[@"k"])[@"value"] isEqual:NSNull.null]);
  CHECK([call(s,@"storageInfo",@[])[@"currentSize"] isEqual:@0]);
  CHECK([call(s,@"storageInfo",@[])[@"limitSize"] isEqual:@256]);
  call(s,@"storageSet",@[@"k",@"a\0b"]);
  CHECK([call(s,@"storageGet",@[@"k"])[@"value"] isEqual:@"a\0b"]);
  call(s,@"storageSet",@[@"k",repeat(@"a",1020)]);
  CHECK([call(s,@"storageInfo",@[])[@"currentSize"] isEqual:@1]);
  call(s,@"storageSet",@[@"k",repeat(@"a",1021)]);
  CHECK([call(s,@"storageInfo",@[])[@"currentSize"] isEqual:@2]);
  call(s,@"storageSet",@[repeat(@"🐱",64),@"你好"]);
  call(s,@"storageSet",@[@"k",repeat(@"🐱",16384)]);
  call(s,@"storageSet",@[@"k",repeat(@"🐱",16385)],@"value_too_large");
  CHECK([call(session(@"bililite",a),@"storageGet",@[@"k"])[@"value"] isEqual:repeat(@"🐱",16384)]);
  CHECK([call(session(@"bililite",b),@"storageGet",@[@"k"])[@"value"] isEqual:NSNull.null]);
  CHECK([call(session(@"libretv",a),@"storageGet",@[@"k"])[@"value"] isEqual:NSNull.null]);
  CHECK([call(s,@"storageRemove",@[@"k"])[@"removed"] isEqual:@YES]);
  CHECK([call(s,@"storageRemove",@[@"k"])[@"removed"] isEqual:@NO]);
  call(s,@"storageClear",@[]);
  for (NSString *key in @[@"z",@"b",@"a",@"y"]) {
    call(s,@"storageSet",@[key,repeat(@"x",65532)]);
  }
  CHECK([call(s,@"storageInfo",@[])[@"currentSize"] isEqual:@256]);
  NSArray *sorted = @[@"a",@"b",@"y",@"z"];
  CHECK([call(s,@"storageInfo",@[])[@"keys"] isEqual:sorted]);
  call(s,@"storageSet",@[@"a",repeat(@"x",65533)],@"storage_full");
  CHECK([call(s,@"storageGet",@[@"a"])[@"value"] length] == 65532);
  call(s,@"storageSet",@[@"p",@""],@"storage_full");
  call(s,@"storageClear",@[]);

  // Two distinct host instances sharing an account must not lose updates.
  PHLynxStorage *other = session(@"bililite",a);
  dispatch_apply(256,dispatch_get_global_queue(QOS_CLASS_UTILITY,0),^(size_t index){
    @autoreleasepool {
      call(index % 2 ? s : other,@"storageSet",@[@(index).stringValue,@"test"]);
    }
  });
  CHECK([call(s,@"storageInfo",@[])[@"keys"] count] == 256);
  call(s,@"storageSet",@[@"end",@""],@"storage_full");
  call(s,@"storageSet",@[@"0",@"changed"]);
  [s setForeground:NO];
  call(s,@"storageGet",@[@"0"],@"consent_required");
  call(s,@"storageClear",@[],@"consent_required");
  [s setForeground:YES];
  CHECK([call(s,@"storageGet",@[@"0"])[@"value"] isEqual:@"changed"]);
  [s close];
  [s setForeground:YES];
  call(s,@"storageGet",@[@"0"],@"closed");
  call(s,@"storageSet",@[@"0",@"replaced"],@"closed");
  CHECK([call(other,@"storageGet",@[@"0"])[@"value"] isEqual:@"changed"]);
  call(other,@"storageClear",@[]);

  PHLynxStorage *tv = session(@"libretv",a);
  NSString *config = @"{\"address\":\"https://media.example.invalid/base\",\"source\":\"\"}";
  call(tv,@"storageSet",@[@"server",config]);
  for (NSString *raw in @[@"{}",@"[]",
      @"{\"address\":\"https://u:p@media.invalid\",\"address\":\"https://media.invalid\"}",
      @"{\"address\":\"https://u:p@media.invalid\"}",
      @"{\"address\":\"https://media.invalid\",\"source\":\"https://media.invalid/?x=y\"}",
      @"{\"address\":\"https://media.invalid\",\"password\":\"x\"}"]) {
    call(tv,@"storageSet",@[@"server",raw],@"invalid_value");
  }
  CHECK([call(tv,@"storageGet",@[@"server"])[@"value"] isEqual:config]);

  NSURL *file = [root URLByAppendingPathComponent:
      [NSString stringWithFormat:@"PHub-Lynx-v1/%@/libretv/entries.plist",a]];
  NSDictionary *attributes = [NSFileManager.defaultManager attributesOfItemAtPath:file.path error:nil];
  CHECK([attributes filePosixPermissions] == 0600);
  NSURL *pending = [file.URLByDeletingLastPathComponent URLByAppendingPathComponent:@"pending.plist"];
  CHECK([@"partial" writeToURL:pending atomically:YES encoding:NSUTF8StringEncoding error:nil]);
  CHECK([call(tv,@"storageGet",@[@"server"])[@"value"] isEqual:config]);
  CHECK(![NSFileManager.defaultManager fileExistsAtPath:pending.path]);
  CHECK([@"bad" writeToURL:file atomically:YES encoding:NSUTF8StringEncoding error:nil]);
  call(tv,@"storageInfo",@[],@"storage_error");
  call(tv,@"storageSet",@[@"other",@"v"],@"storage_error");
  call(tv,@"storageClear",@[]);
  CHECK(![NSFileManager.defaultManager fileExistsAtPath:file.path]);
  CHECK([NSFileManager.defaultManager createSymbolicLinkAtURL:file withDestinationURL:root error:nil]);
  call(tv,@"storageInfo",@[],@"storage_error");
  call(tv,@"storageClear",@[]);
  CHECK([NSFileManager.defaultManager fileExistsAtPath:root.path]);
}

int main() {
  @autoreleasepool {
    NSURL *root = [[NSURL fileURLWithPath:NSTemporaryDirectory() isDirectory:YES]
        URLByAppendingPathComponent:NSUUID.UUID.UUIDString];
    run(root);
    CHECK([NSFileManager.defaultManager removeItemAtURL:root error:nil]);
    puts("PASS Lynx storage: owner/app isolation, quotas, UTF-8, concurrent access, lifecycle, server policy, corruption");
  }
  return 0;
}
