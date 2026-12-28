#import "PHProxy.h"
#import <CFNetwork/CFNetwork.h>

static NSString *endpoint(NSString *scheme, NSString *host, NSInteger port) {
  if (!host.length || host.length > 253 || port < 1 || port > 65535) return nil;
  NSCharacterSet *allowed = [NSCharacterSet characterSetWithCharactersInString:
      @"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789.-:"];
  if ([host rangeOfCharacterFromSet:allowed.invertedSet].location != NSNotFound) return nil;
  if ([host containsString:@":"]) host = [NSString stringWithFormat:@"[%@]",host];
  return [NSString stringWithFormat:@"%@://%@:%ld",scheme,host,(long)port];
}

NSString *PHProxyRoute(NSString *setting, NSURL *url, NSDictionary *system) {
  if ([setting isEqual:@"direct"]) return setting;
  if ([setting isEqual:@"system"]) {
    if (!system) return nil;
    NSArray *routes = CFBridgingRelease(CFNetworkCopyProxiesForURL(
        (__bridge CFURLRef)url, (__bridge CFDictionaryRef)system));
    NSDictionary *route = routes.firstObject;
    NSString *type = route[(__bridge NSString *)kCFProxyTypeKey];
    if ([type isEqual:(__bridge NSString *)kCFProxyTypeNone]) return @"direct";
    BOOL socks = [type isEqual:(__bridge NSString *)kCFProxyTypeSOCKS];
    if (!socks && ![type isEqual:(__bridge NSString *)kCFProxyTypeHTTP] &&
        ![type isEqual:(__bridge NSString *)kCFProxyTypeHTTPS]) return nil;
    return endpoint(socks ? @"socks5" : @"http",route[(__bridge NSString *)kCFProxyHostNameKey],
        [route[(__bridge NSString *)kCFProxyPortNumberKey] integerValue]);
  }
  NSURL *proxy = [NSURL URLWithString:setting];
  if (![@[@"http",@"socks5"] containsObject:proxy.scheme ?: @""]) return nil;
  NSString *normalized = endpoint(proxy.scheme,proxy.host,proxy.port.integerValue);
  return [setting isEqual:normalized] ? normalized : nil;
}

NSString *PHProxyForURL(NSURL *url) {
  NSString *path = [NSHomeDirectory() stringByAppendingPathComponent:@"Library/Application Support/PHub/host-proxy-v2"];
  NSError *error = nil;
  NSString *setting = [NSString stringWithContentsOfFile:path encoding:NSUTF8StringEncoding error:&error];
  if (!setting && [error.domain isEqual:NSCocoaErrorDomain] && error.code == NSFileReadNoSuchFileError) {
    NSString *legacy = [path.stringByDeletingLastPathComponent stringByAppendingPathComponent:@"host-proxy-v1"];
    setting = [NSString stringWithContentsOfFile:legacy encoding:NSUTF8StringEncoding error:&error];
  }
  if (!setting && [error.domain isEqual:NSCocoaErrorDomain] && error.code == NSFileReadNoSuchFileError)
    setting = @"system";
  if (!setting.length || setting.length > 300) return nil;
  NSDictionary *system = [setting isEqual:@"system"] ?
      CFBridgingRelease(CFNetworkCopySystemProxySettings()) : nil;
  return PHProxyRoute(setting,url,system);
}

NSDictionary *PHSessionProxy(NSString *route) {
  if ([route isEqual:@"direct"]) return @{};
  NSURL *proxy = [NSURL URLWithString:route];
  if ([proxy.scheme isEqual:@"socks5"])
    return @{@"SOCKSEnable":@1,@"SOCKSProxy":proxy.host,@"SOCKSPort":proxy.port};
  return @{@"HTTPEnable":@1,@"HTTPProxy":proxy.host,@"HTTPPort":proxy.port,
           @"HTTPSEnable":@1,@"HTTPSProxy":proxy.host,@"HTTPSPort":proxy.port};
}
