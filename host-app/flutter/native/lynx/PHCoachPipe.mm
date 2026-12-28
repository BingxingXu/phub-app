#import "PHCoachPipe.h"
#include <cmath>

namespace {
NSDictionary *failure(NSString *code) {
  return @{@"ok":@NO, @"error":@{@"code":code, @"message":@"语音陪玩未连接或已结束"}};
}
BOOL text(id value) {
  return [value isKindOfClass:NSString.class] &&
      [value stringByTrimmingCharactersInSet:NSCharacterSet.whitespaceAndNewlineCharacterSet].length;
}
BOOL boolean(id value) {
  return value && CFGetTypeID((__bridge CFTypeRef)value) == CFBooleanGetTypeID();
}
BOOL integer(id value, long long minimum) {
  if (![value isKindOfClass:NSNumber.class] || boolean(value)) return NO;
  double n = [value doubleValue];
  return n >= minimum && n <= 9007199254740991.0 && n == std::floor(n);
}
NSData *encode(NSDictionary *object) {
  return [NSJSONSerialization dataWithJSONObject:object options:NSJSONWritingWithoutEscapingSlashes error:nil];
}
NSDictionary *decode(NSData *bytes) {
  if (!bytes.length || bytes.length > 8192) return nil;
  id value = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
  return [value isKindOfClass:NSDictionary.class] ? value : nil;
}
BOOL validSnapshot(NSDictionary *snapshot) {
  if (![snapshot isKindOfClass:NSDictionary.class] || ![snapshot[@"state"] isKindOfClass:NSDictionary.class])
    return NO;
  NSString *event = snapshot[@"event"];
  id announce = snapshot[@"announce"];
  if (snapshot.count != 1u + (event != nil) + (announce != nil) ||
      (event && (!text(event) || event.length > 80)) ||
      (announce && (!boolean(announce) || ([announce boolValue] && !event)))) return NO;
  NSUInteger size = encode(snapshot).length;
  return size && size <= 1024;
}
NSString *safeError(NSString *value) {
  // The transport may not expose diagnostics or arbitrary text to the game.
  return [@[@"closed",@"cancelled",@"unavailable",@"consent_required",@"permission_required",
      @"account_required",@"network_error",@"timeout",@"busy",@"invalid_value",@"session_expired",
      @"budget_exhausted",@"stale_turn",@"connect_failed",@"character_required",
      @"microphone_denied",@"audio_unavailable"] containsObject:value]
      ? value : @"unavailable";
}
}

@implementation PHCoachPipe {
  BOOL (^_foreground)(void);
  PHCoachSession _valid;
  PHCoachConsent _consent;
  void (^_send)(NSString *);
  void (^_emit)(NSString *, NSString *);
  BOOL _closed, _active;
  NSTimeInterval _preparedUntil;
  NSString *_handle, *_stream, *_pendingID, *_operation;
  NSNumber *_revision;
  long long _seq;
  PHCoachReply _reply;
}

- (instancetype)initWithForeground:(BOOL (^)(void))foreground validSession:(PHCoachSession)validSession
                           consent:(PHCoachConsent)consent send:(void (^)(NSString *))send
                              emit:(void (^)(NSString *,NSString *))emit {
  if (!(self = [super init]) || !foreground || !validSession || !consent || !send || !emit) return nil;
  _foreground = [foreground copy];
  _valid = [validSession copy];
  _consent = [consent copy];
  _send = [send copy];
  _emit = [emit copy];
  return self;
}

- (void)sendPacket:(NSDictionary *)packet {
  _send([encode(packet) base64EncodedStringWithOptions:0]);
}

- (PHCoachReply)takeReply {
  PHCoachReply pending = _reply;
  _reply = nil;
  _pendingID = nil;
  _operation = nil;
  return pending;
}

// Retire the stream before sending or invoking external blocks. Even a
// synchronous host reply or duplicate consent completion cannot resurrect it.
- (void)end:(NSDictionary *)result stopHost:(BOOL)stopHost {
  NSString *stream = _stream;
  BOOL notify = _active && !_closed;
  BOOL stopping = [_operation isEqual:@"stop"];
  PHCoachReply callback = [self takeReply];
  _preparedUntil = 0;
  _active = NO;
  _stream = _handle = nil;
  _revision = nil;
  _seq = 0;
  if (stream && stopHost && !stopping)
    [self sendPacket:@{@"id":NSUUID.UUID.UUIDString,@"op":@"stop",@"stream":stream}];
  if (notify) _emit(@"hostLiveEnded",stream);
  if (callback) callback(result);
}
- (void)revoke { [self end:failure(@"cancelled") stopHost:YES]; }
- (void)close {
  _closed = YES;
  [self end:failure(@"closed") stopHost:YES];
  _foreground = nil; _valid = nil; _consent = nil; _send = nil; _emit = nil;
}

- (NSTimeInterval)timeoutFor:(NSString *)op {
  if ([op isEqual:@"consent"]) return 60;
  return [op isEqual:@"start"] ? 30 : 8;
}
- (void)begin:(NSString *)op reply:(PHCoachReply)reply {
  NSString *ticket = NSUUID.UUID.UUIDString;
  _pendingID = ticket;
  _operation = op;
  _reply = [reply copy];
  __weak PHCoachPipe *weak = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW,(int64_t)([self timeoutFor:op]*NSEC_PER_SEC)),
      dispatch_get_main_queue(), ^{
    PHCoachPipe *pipe = weak;
    if (pipe && [ticket isEqual:pipe->_pendingID]) [pipe end:failure(@"timeout") stopHost:YES];
  });
}

// Maintain the binding even during silence, when no captions or updates arrive.
- (void)watch:(NSString *)stream {
  __weak PHCoachPipe *weak = self;
  dispatch_after(dispatch_time(DISPATCH_TIME_NOW,NSEC_PER_SEC),dispatch_get_main_queue(), ^{
    PHCoachPipe *pipe = weak;
    if (!pipe || ![stream isEqual:pipe->_stream]) return;
    if (!pipe->_foreground() || !pipe->_valid(pipe->_handle,pipe->_revision)) [pipe revoke];
    else [pipe watch:stream];
  });
}

- (void)start:(NSDictionary *)request reply:(PHCoachReply)reply {
  _preparedUntil = 0;
  if (!_foreground() || !_valid(request[@"handle"],request[@"expectedRevision"]))
    return reply(failure(@"closed"));
  _handle = request[@"handle"];
  _revision = request[@"expectedRevision"];
  _stream = NSUUID.UUID.UUIDString;
  [self begin:@"start" reply:reply];
  [self watch:_stream];
  [self sendPacket:@{@"op":@"start",@"stream":_stream,@"id":_pendingID,@"snapshot":request[@"snapshot"]}];
}

- (void)prompt:(NSDictionary *)request reply:(PHCoachReply)reply {
  [self begin:@"consent" reply:reply];
  NSString *ticket = _pendingID;
  __weak PHCoachPipe *weak = self;
  _consent(^(BOOL accepted) {
    PHCoachPipe *pipe = weak;
    if (!pipe || ![ticket isEqual:pipe->_pendingID]) return;
    PHCoachReply complete = [pipe takeReply];
    if (!pipe->_foreground()) return complete(failure(@"closed"));
    if (!request) {
      // prepareLiveCoach is issued before createSession. It does not connect
      // the microphone. Consume this one-shot decision on the next valid start.
      pipe->_preparedUntil = accepted ? NSProcessInfo.processInfo.systemUptime + 90 : 0;
      return complete(@{@"ok":@YES,@"granted":@(accepted)});
    }
    if (!accepted) return complete(failure(@"consent_required"));
    [pipe start:request reply:complete];
  });
}

- (void)invoke:(NSString *)operation request:(NSString *)rawJSON reply:(PHCoachReply)reply {
  if (_closed) return reply(failure(@"closed"));
  if (!_foreground()) { [self revoke]; return reply(failure(@"closed")); }
  NSDictionary *request = text(rawJSON) && rawJSON.length <= 8192 ?
      decode([rawJSON dataUsingEncoding:NSUTF8StringEncoding]) : nil;
  if (!request) return reply(failure(@"invalid_value"));
  if (!integer(request[@"protocolVersion"],1) || [request[@"protocolVersion"] longLongValue] != 1)
    return reply(failure(@"version_mismatch"));
  BOOL prepare = [operation isEqual:@"prepareLiveCoach"];
  BOOL start = [operation isEqual:@"startLiveCoach"];
  BOOL update = [operation isEqual:@"updateLiveCoach"];
  BOOL stop = [operation isEqual:@"stopLiveCoach"];
  if (!(prepare || start || update || stop)) return reply(failure(@"unavailable"));
  if (prepare) {
    if (request.count != 1) return reply(failure(@"invalid_value"));
    if (_stream || _reply) return reply(failure(@"busy"));
    _preparedUntil = 0;
    return [self prompt:nil reply:reply];
  }
  NSString *handle = request[@"handle"];
  if (!text(handle) || handle.length > 128) return reply(failure(@"closed"));
  if (start) {
    if (request.count != 4 || !integer(request[@"expectedRevision"],0) || !validSnapshot(request[@"snapshot"]))
      return reply(failure(@"invalid_value"));
    if (_stream || _reply) return reply(failure(@"busy"));
    if (!_valid(handle,nil)) return reply(failure(@"closed"));
    if (!_valid(handle,request[@"expectedRevision"])) return reply(failure(@"stale_turn"));
    if (_preparedUntil > NSProcessInfo.processInfo.systemUptime) return [self start:request reply:reply];
    return [self prompt:request reply:reply];
  }
  if (!_active || ![_handle isEqual:handle] || ![_stream isEqual:request[@"stream"]])
    return reply(failure(@"closed"));
  if (!_valid(_handle,nil)) { [self revoke]; return reply(failure(@"closed")); }
  if (request.count != (update ? 5u : 3u)) return reply(failure(@"invalid_value"));
  if (update) {
    if (!integer(request[@"seq"],1) || !validSnapshot(request[@"snapshot"])) return reply(failure(@"invalid_value"));
    if ([request[@"seq"] longLongValue] <= _seq) return reply(failure(@"stale_turn"));
    if (_reply) return reply(failure(@"busy"));
    _seq = [request[@"seq"] longLongValue];
    [self begin:@"update" reply:reply];
    [self sendPacket:@{@"op":@"update",@"id":_pendingID,@"stream":_stream,
                       @"snapshot":request[@"snapshot"],@"seq":request[@"seq"]}];
    return;
  }
  if ([_operation isEqual:@"stop"]) return reply(failure(@"busy"));
  PHCoachReply pending = [self takeReply];
  [self begin:@"stop" reply:reply];
  [self sendPacket:@{@"op":@"stop",@"id":_pendingID,@"stream":_stream}];
  if (pending) pending(failure(@"cancelled"));
}

- (void)receive:(NSString *)base64 {
  if (_closed || !_stream || !text(base64) || base64.length > 8192) return;
  NSData *bytes = [[NSData alloc] initWithBase64EncodedString:base64 options:0];
  if (![[bytes base64EncodedStringWithOptions:0] isEqual:base64]) return;
  NSDictionary *packet = decode(bytes);
  if (!packet) return;
  if (!_foreground() || !_valid(_handle,_revision)) return [self revoke];
  BOOL stopping = [_operation isEqual:@"stop"];
  if (packet[@"event"]) {
    if (packet.count != 3 || ![_stream isEqual:packet[@"stream"]] ||
        ![packet[@"value"] isKindOfClass:NSString.class]) return;
    if ([packet[@"event"] isEqual:@"ended"])
      return [self end:stopping ? @{@"ok":@YES} : failure(@"closed") stopHost:NO];
    if (_active && !stopping && [packet[@"event"] isEqual:@"caption"] && [packet[@"value"] length] <= 2048)
      _emit(@"hostLiveCaption", [NSString stringWithFormat:@"%@|%@",_stream,packet[@"value"]]);
    return;
  }
  if (!_pendingID || ![_pendingID isEqual:packet[@"id"]]) return;
  BOOL ok = boolean(packet[@"ok"]) && [packet[@"ok"] boolValue];
  if (!ok || packet.count != 2) {
    BOOL error = boolean(packet[@"ok"]) && !ok && packet.count == 3 && text(packet[@"code"]);
    return [self end:failure(error ? safeError(packet[@"code"]) : @"invalid_response") stopHost:YES];
  }
  if (stopping) return [self end:@{@"ok":@YES} stopHost:NO];
  BOOL start = [_operation isEqual:@"start"];
  PHCoachReply complete = [self takeReply];
  _active = YES;
  _revision = nil;
  complete(start ? @{@"ok":@YES,@"stream":_stream} : @{@"ok":@YES});
}
@end
