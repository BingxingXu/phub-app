#import <Foundation/Foundation.h>

// Host settings are never read from a miniapp manifest or JS request.
// "direct" means use the existing public-IP checks. nil fails the request.
NSString *PHProxyForURL(NSURL *url);
NSString *PHProxyRoute(NSString *setting, NSURL *url, NSDictionary *system);
NSDictionary *PHSessionProxy(NSString *route);
