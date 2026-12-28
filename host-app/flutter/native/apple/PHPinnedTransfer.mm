#if PHUB_MAC_PINNED_HTTP
#import "PHPinnedTransfer.h"
#include <atomic>
#include <curl/curl.h>
#include <memory>
#include <netdb.h>

// Per-hop state. Never share a cookie engine, DNS cache, connection or proxy
// with any other request. No URL, header or error text enters diagnostics.
namespace {
struct Transfer {
  std::atomic<bool> cancelled{false};
  NSUInteger limit = 0;
  NSString *route = nil;
  int proxyPort = 0;
  NSArray<NSString *> *addresses = nil;
  NSMutableData *body = [NSMutableData data];
  NSMutableDictionary *headers = [NSMutableDictionary dictionary];
  NSUInteger headerBytes = 0;
};

int progress(void *opaque, curl_off_t, curl_off_t, curl_off_t, curl_off_t) {
  return static_cast<Transfer *>(opaque)->cancelled ? 1 : 0;
}

curl_socket_t openSocket(void *opaque, curlsocktype purpose, curl_sockaddr *address) {
  if (purpose != CURLSOCKTYPE_IPCXN || static_cast<Transfer *>(opaque)->cancelled ||
      (static_cast<Transfer *>(opaque)->proxyPort ? address->family != AF_INET && address->family != AF_INET6 : !PHPublicAddress(&address->addr))) return CURL_SOCKET_BAD;
  auto port = static_cast<Transfer *>(opaque)->proxyPort;
  if (port) {
    auto peerPort = address->family == AF_INET ? reinterpret_cast<sockaddr_in*>(&address->addr)->sin_port :
        reinterpret_cast<sockaddr_in6*>(&address->addr)->sin6_port;
    if (ntohs(peerPort) != port) return CURL_SOCKET_BAD;
  }
  char ip[NI_MAXHOST];
  if (getnameinfo(&address->addr,address->addrlen,ip,sizeof(ip),nullptr,0,NI_NUMERICHOST))
    return CURL_SOCKET_BAD;
  NSString *numeric = address->family == AF_INET6 ? [NSString stringWithFormat:@"[%s]",ip] : @(ip);
  if (![static_cast<Transfer *>(opaque)->addresses containsObject:numeric]) return CURL_SOCKET_BAD;
  return socket(address->family, address->socktype, address->protocol);
}

size_t receive(char *bytes, size_t size, size_t count, void *opaque) {
  auto task = static_cast<Transfer *>(opaque);
  size_t n = size * count;
  if (task->cancelled || n > task->limit - task->body.length) return 0;
  [task->body appendBytes:bytes length:n];
  return n;
}

size_t header(char *bytes, size_t size, size_t count, void *opaque) {
  auto task = static_cast<Transfer *>(opaque);
  size_t n = size * count;
  if (task->cancelled || n > 65536 - task->headerBytes) return 0;
  task->headerBytes += n;
  NSString *line = [[NSString alloc] initWithBytes:bytes length:n encoding:NSISOLatin1StringEncoding];
  if ([line hasPrefix:@"HTTP/"]) [task->headers removeAllObjects];
  NSRange colon = [line rangeOfString:@":"];
  if (colon.location == NSNotFound) return n;
  NSString *name = [line substringToIndex:colon.location].lowercaseString;
  if (![@[@"location",@"content-range",@"content-type",@"set-cookie"] containsObject:name]) return n;
  NSString *value = [[line substringFromIndex:NSMaxRange(colon)]
      stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet];
  if (task->headers[name]) {
    if (![name isEqual:@"set-cookie"]) return 0;
    value = [NSString stringWithFormat:@"%@, %@",task->headers[name],value];
  }
  task->headers[name] = value;
  return n;
}

// Only the validated addresses are installed for this exact origin. The socket
// callback checks the actual peer again, including any IPv6 candidate.
bool perform(NSURLRequest *request, NSArray<NSString *> *addresses, Transfer *task,
             long *status) {
  static dispatch_once_t once;
  static bool initialized;
  dispatch_once(&once, ^{ initialized = curl_global_init(CURL_GLOBAL_DEFAULT) == CURLE_OK; });
  if (!initialized || task->cancelled || !addresses.count || !PHOrigin(request.URL)) return false;
  task->addresses = [addresses copy];
  auto easy = std::unique_ptr<CURL, decltype(&curl_easy_cleanup)>(curl_easy_init(), curl_easy_cleanup);
  if (!easy) return false;
  NSURL *proxy = [task->route isEqual:@"direct"] ? nil : [NSURL URLWithString:task->route];
  task->proxyPort = proxy.port.intValue;
  if (proxy && !task->proxyPort) return false;
  NSString *pin = [NSString stringWithFormat:@"%@:%d:%@",proxy ? proxy.host : request.URL.host.lowercaseString,
      proxy ? task->proxyPort : 443,
      [addresses componentsJoinedByString:@","]];
  using List = std::unique_ptr<curl_slist, decltype(&curl_slist_free_all)>;
  List resolve(curl_slist_append(nullptr, pin.UTF8String),curl_slist_free_all);
  if (!resolve) return false;
  List headers(nullptr,curl_slist_free_all);
  for (NSString *name in request.allHTTPHeaderFields) {
    NSString *line = [NSString stringWithFormat:@"%@: %@",name,request.allHTTPHeaderFields[name]];
    auto updated = curl_slist_append(headers.get(),line.UTF8String);
    if (!updated) return false;
    headers.release();
    headers.reset(updated);
  }
  // Rebuild the authority from the validated ASCII host to avoid parser
  // differences between Foundation and libcurl for escaped authorities.
  NSURLComponents *url = [NSURLComponents componentsWithURL:request.URL resolvingAgainstBaseURL:YES];
  NSMutableString *target = [PHOrigin(request.URL) mutableCopy];
  [target appendString:url.percentEncodedPath.length ? url.percentEncodedPath : @"/"];
  if (url.percentEncodedQuery) [target appendFormat:@"?%@",url.percentEncodedQuery];
#define SET(option,value) if (curl_easy_setopt(easy.get(),CURLOPT_##option,value) != CURLE_OK) return false
  SET(URL,target.UTF8String);
  if (proxy) {
    NSString *endpoint = [task->route stringByReplacingOccurrencesOfString:@"socks5://" withString:@"socks5h://"];
    SET(PROXY,endpoint.UTF8String);
    SET(NOPROXY,"");
    SET(HTTPPROXYTUNNEL,1L);
    SET(SUPPRESS_CONNECT_HEADERS,1L);
  } else SET(PROXY,"");
  SET(RESOLVE,resolve.get());
  SET(OPENSOCKETFUNCTION,openSocket);
  SET(OPENSOCKETDATA,task);
  SET(SSL_VERIFYPEER,1L);
  SET(SSL_VERIFYHOST,2L);
  SET(FOLLOWLOCATION,0L);
  SET(NOSIGNAL,1L);
  SET(TIMEOUT,20L);
  SET(CONNECTTIMEOUT,10L);
  SET(HTTPHEADER,headers.get());
  SET(HEADERFUNCTION,header);
  SET(HEADERDATA,task);
  SET(WRITEFUNCTION,receive);
  SET(WRITEDATA,task);
  SET(NOPROGRESS,0L);
  SET(XFERINFOFUNCTION,progress);
  SET(XFERINFODATA,task);
  NSData *body = request.HTTPBody;
  if ([request.HTTPMethod isEqual:@"POST"]) {
    SET(POSTFIELDSIZE,(long)body.length);
    SET(COPYPOSTFIELDS,body.length ? (const char *)body.bytes : "");
  }
#undef SET
  return curl_easy_perform(easy.get()) == CURLE_OK &&
         curl_easy_getinfo(easy.get(),CURLINFO_RESPONSE_CODE,status) == CURLE_OK;
}
}

dispatch_block_t PHPinnedFetch(NSURLRequest *request, NSArray<NSString *> *addresses, NSString *route,
                               NSUInteger limit, PHBytes completion) {
  auto transfer = std::make_shared<Transfer>();
  transfer->limit = limit;
  transfer->route = route;
  dispatch_async(dispatch_get_global_queue(QOS_CLASS_UTILITY,0), ^{
    @autoreleasepool {
      long status = 0;
      BOOL ok = perform(request, addresses, transfer.get(), &status);
      NSHTTPURLResponse *response = ok ? [[NSHTTPURLResponse alloc]
          initWithURL:request.URL statusCode:status HTTPVersion:nil headerFields:transfer->headers] : nil;
      dispatch_async(dispatch_get_main_queue(), ^{
        if (!transfer->cancelled) completion(response ? transfer->body : nil, response);
      });
    }
  });
  return ^{ transfer->cancelled = true; };
}
#endif
