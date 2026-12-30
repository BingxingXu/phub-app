#import "PHReviewedApps.h"
#import "PHDirect.h"
#import "../lynx/PHMacPage.h"
#import <AVKit/AVKit.h>
#include "lynx_native_view.h"
#include "MacImages.h"

// One helper process per application. Per-window JS callbacks must return on
// the Lynx runtime thread; URLSession completions never enter N-API directly.
static PHDirect *direct;
static PHMacPage *macPage;
static void deliver(napi_env env,napi_value callback,void *,void *payload) {
  NSData *data = CFBridgingRelease(payload);
  if (!env || !callback) return;
  napi_handle_scope scope;
  if (napi_open_handle_scope(env,&scope) != napi_ok) { report("error callback"); return; }
  napi_value raw, receiver, result;
  if (napi_get_global(env,&receiver) != napi_ok ||
      napi_create_string_utf8(env,(const char *)data.bytes,data.length,&raw) != napi_ok ||
      napi_call_function(env,receiver,callback,1,&raw,&result) != napi_ok)
    report("error callback");
  napi_close_handle_scope(env,scope);
}

template<const Method &method, bool local = false>
static napi_value directCall(napi_env env, napi_callback_info info) {
  // An offline app still gets the original synchronous unavailable response.
  if (local ? !macPage : !direct) return hostCall<method>(env,info);
  napi_value args[method.argc], receiver, name;
  size_t n = method.argc;
  if (napi_get_cb_info(env,info,&n,args,&receiver,nullptr)!=napi_ok || n!=method.argc) return nullptr;
  NSMutableArray *values = [NSMutableArray array];
  for (size_t i=0; i+1<n; ++i) {
    size_t width = 0;
    if (napi_get_value_string_utf8(env,args[i],nullptr,0,&width)!=napi_ok || width>1024*1024)
      return hostCall<method>(env,info);
    std::vector<char> buffer(width+1);
    if (napi_get_value_string_utf8(env,args[i],buffer.data(),buffer.size(),nullptr)!=napi_ok)
      return hostCall<method>(env,info);
    [values addObject:[[NSString alloc] initWithBytes:buffer.data() length:width encoding:NSUTF8StringEncoding] ?: @""];
  }
  napi_threadsafe_function tsfn;
  if (napi_create_string_utf8(env,method.name,NAPI_AUTO_LENGTH,&name)!=napi_ok ||
      napi_create_threadsafe_function(env,args[n-1],nullptr,name,1,1,nullptr,nullptr,nullptr,deliver,&tsfn)!=napi_ok)
    return hostCall<method>(env,info);
  dispatch_async(dispatch_get_main_queue(), ^{
    PHGameAnswer completion = ^(NSDictionary *result) {
      NSData *json = [NSJSONSerialization dataWithJSONObject:result options:0 error:nil];
      void *payload = (__bridge_retained void *)json;
      napi_status status = napi_call_threadsafe_function(tsfn,payload,napi_tsfn_nonblocking);
      if (status != napi_ok) {
        CFBridgingRelease(payload);
        if (status != napi_closing) report("error callback");
      }
      if (status != napi_closing) napi_release_threadsafe_function(tsfn,napi_tsfn_release);
      if (local && status == napi_ok) report(("bridge " + std::string(method.name)).c_str());
    };
    if (local) [macPage invoke:@(method.name) arguments:values reply:completion];
    else if (!strcmp(method.name,"pageCapability")) {
      completion([PHDirectPlayer page:direct operation:values[0] json:values[1]]);
    } else if (!strcmp(method.name,"releaseImage")) {
      pageImages->release(values[0]);
      completion(@{@"ok":@YES});
    } else if (!strcmp(method.name,"prepareImage")) {
      NSDictionary *failure = @{@"ok":@NO,@"error":@{@"code":@"unavailable",@"message":@"图片不可用"}};
      if (![values[1] isEqual:@"{}"]) { completion(failure); return; }
      [direct readImage:values[0] reply:^(NSData *bytes, NSHTTPURLResponse *response) {
        completion(response.statusCode==200 ? (pageImages->store(bytes) ?: failure) : failure);
      }];
    } else [direct invoke:@(method.name) arguments:values reply:completion];
  });
  return nullptr;
}

#import "PHMacVideo.h"

class PHVideoElement final : public LynxNativeView {
  NSView *container;
  PHMacVideo *view;
  PHDirectPlayer *controller;
  NSString *primary;
  NSString *sources;
  NSString *tracks;
  NSString *playbackID;
  NSString *qualityMenu;
  bool keySet = false, kidSet = false, licensed = false, analysis = false;
 public:
  explicit PHVideoElement(void *p) : container((__bridge NSView *)p) {}
  bool OnCreate() override {
    view = [PHMacVideo new];
    view.firstFrame = ^{
      report("media firstFrame");
      TriggerEvent("firstframe",LynxValue(LynxValue::kCreateAsMapTag));
    };
    controller = [[PHDirectPlayer alloc] initWithContext:direct];
    view.player = controller.player;
    view.controller = controller;
    controller.onDanmaku = ^(AVPlayerItem *item,NSArray *rows) {
      [view.danmaku displayItem:item rows:rows];
    };
    controller.onEnded = ^(NSDictionary *payload) {
      LynxValue detail(LynxValue::kCreateAsMapTag);
      if (payload[@"playbackId"]) detail.SetProperty("playbackId",LynxValue([payload[@"playbackId"] UTF8String]));
      TriggerEvent("ended",std::move(detail));
    };
    controller.onQualityMenu = ^(NSArray *options,NSString *current) {
      [view displayQualities:options current:current];
    };
    controller.onQualityEvent = ^(NSString *event,NSDictionary *payload) {
      LynxValue detail(LynxValue::kCreateAsMapTag);
      for (NSString *key in payload) detail.SetProperty(key.UTF8String,LynxValue([payload[key] UTF8String]));
      TriggerEvent(event.UTF8String,std::move(detail));
    };
    view.showsFullScreenToggleButton = YES;
    view.showsSharingServiceButton = NO;
    view.allowsPictureInPicturePlayback = NO;
    controller.onTimeUpdate = ^(double current,double duration) {
      LynxValue detail(LynxValue::kCreateAsMapTag);
      detail.SetProperty("current",LynxValue(current));
      detail.SetProperty("duration",LynxValue(duration));
      TriggerEvent("timeupdate",std::move(detail));
    };
    controller.onFailure = ^{
      report("media failed");
      LynxValue detail(LynxValue::kCreateAsMapTag);
      detail.SetProperty("code",LynxValue("video_error"));
      TriggerEvent("error",std::move(detail));
    };
    return true;
  }
  void OnAttach() override { [container addSubview:view]; }
  void OnDetach() override { [controller pause]; [view removeFromSuperview]; }
  void OnDestroy() override {
    view.firstFrame = nil;
    controller.onQualityMenu = nil;
    controller.onQualityEvent = nil;
    controller.onEnded = nil;
    controller.onTimeUpdate = nil;
    controller.onFailure = nil;
    [controller close];
    controller.onDanmaku = nil;
    [view removeFromSuperview];
    view.player = nil;
  }
  void OnLayoutChanged(float left,float top,float width,float height,float scale) override {
    view.frame = NSMakeRect(left,container.isFlipped ? top : container.bounds.size.height-top-height,width,height);
  }
  void OnPropertiesChanged(const LynxValue &props,const LynxValue &) override {
    if (props.HasProperty("muted")) view.player.muted = props.GetProperty("muted").Bool();
    if (props.HasProperty("controls"))
      view.controlsStyle = props.GetProperty("controls").Bool() ? AVPlayerViewControlsStyleDefault : AVPlayerViewControlsStyleNone;
    bool reload = props.HasProperty("media-type") || props.HasProperty("src") || props.HasProperty("media-sources") ||
        props.HasProperty("media-tracks") || props.HasProperty("playback-id") ||
        props.HasProperty("cenc-key") || props.HasProperty("cenc-kid");
    if (!reload && !props.HasProperty("quality-menu") && !props.HasProperty("danmaku") &&
        !props.HasProperty("audio-analysis")) return;
    auto attribute = [&](const char *key) -> NSString * {
      auto value = props.GetProperty(key);
      if (value.Value().type == lynx_value_null || value.Value().type == lynx_value_undefined) return nil;
      auto bytes = value.StdString();
      return [[NSString alloc] initWithBytes:bytes.data() length:bytes.size() encoding:NSUTF8StringEncoding] ?: @"";
    };
    // A new protected item must supply both fields together. Never keep a
    // previous item's key on the component or silently downgrade its source.
    NSString *key = nil, *kid = nil;
    if (props.HasProperty("cenc-key")) { key = attribute("cenc-key"); keySet = key != nil; }
    if (props.HasProperty("cenc-kid")) { kid = attribute("cenc-kid"); kidSet = kid != nil; }
    if (props.HasProperty("src")) {
      NSString *next = attribute("src");
      if (![primary isEqual:next]) licensed = false;
      primary = next;
    }
    licensed = licensed || keySet || kidSet;
    if (props.HasProperty("audio-analysis")) analysis = props.GetProperty("audio-analysis").Bool();
    if (props.HasProperty("media-type")) controller.hlsHint = [attribute("media-type") isEqual:@"hls"];
    if (props.HasProperty("media-sources")) sources = attribute("media-sources");
    if (props.HasProperty("media-tracks")) tracks = attribute("media-tracks");
    if (props.HasProperty("playback-id")) playbackID = attribute("playback-id");
    if (props.HasProperty("quality-menu")) qualityMenu = attribute("quality-menu");
    if (!primary.length) { [controller close]; return; }
    if (licensed && (analysis || (qualityMenu && !playbackID.length) || (reload && (!key || !kid)))) {
      [controller rejectSource];
      return;
    }
    if (reload) [controller load:primary sources:sources tracks:tracks playbackID:playbackID cencKey:key cencKid:kid];
    if (reload || props.HasProperty("quality-menu")) [controller updateQualityMenu:qualityMenu];
    if (props.HasProperty("danmaku")) [controller updateDanmaku:attribute("danmaku")];
  }
  void OnMethodInvoked(const char *name,const LynxValue &params,
                       std::function<void(int,LynxValue&&)> callback) override {
    if (!strcmp(name,"quality")) {
      auto bytes = params.GetProperty("request").StdString();
      NSString *request = [[NSString alloc] initWithBytes:bytes.data() length:bytes.size() encoding:NSUTF8StringEncoding];
      [controller quality:request reply:^(NSDictionary *response) {
        LynxValue result(LynxValue::kCreateAsMapTag);
        result.SetProperty("success",LynxValue(bool([response[@"success"] boolValue])));
        for (NSString *key in @[@"data",@"errorCode"]) {
          if (response[key]) result.SetProperty(key.UTF8String,LynxValue([response[key] UTF8String]));
        }
        callback(kSuccess,std::move(result));
      }];
      return;
    }
    bool ok = true;
    if (!strcmp(name,"play")) [controller play];
    else if (!strcmp(name,"pause")) [controller pause];
    else if (!strcmp(name,"stop")) [controller stop];
    else if (!strcmp(name,"seek")) {
      double t = params.GetProperty("position").Number();
      if (isfinite(t) && t>=0) [controller seek:CMTimeMakeWithSeconds(t,600)];
      else ok = false;
    } else if (!strcmp(name,"requestFullscreen") || !strcmp(name,"exitFullscreen")) {
      NSWindow *window = container.window;
      if (!window) ok = false;
      else if (!!(window.styleMask & NSWindowStyleMaskFullScreen) != !strcmp(name,"requestFullscreen"))
        [window toggleFullScreen:nil];
    } else ok = false;
    LynxValue result(LynxValue::kCreateAsMapTag);
    result.SetProperty("success",LynxValue(ok));
    callback(ok ? kSuccess : kMethodNotFound,std::move(result));
  }
};

static PHDirect *makeManifestContext(NSDictionary *manifest, NSString *appID, NSString *scope, NSWindow *window) {
  NSArray *hosts = manifest[@"networkHosts"] ?: @[];
  if (![hosts isKindOfClass:NSArray.class] || hosts.count > 64 ||
      (!hosts.count && ![manifest[@"mediaDomains"] isKindOfClass:NSArray.class])) return nil;
  __weak NSWindow *weak = window;
  PHDirect *context = [[PHDirect alloc] initWithOwner:scope ?: NSUUID.UUID.UUIDString appID:appID preview:YES
      manifest:manifest hosts:[NSSet setWithArray:hosts] consent:^(NSArray *origins,BOOL persist,void (^answer)(BOOL)) {
    NSWindow *source = weak;
    NSWindow *owner = source && source == PHInlineVideoWindow && PHFullScreenVideoWindow.isKeyWindow
        ? PHFullScreenVideoWindow : source;
    if (!owner.isKeyWindow || owner.attachedSheet) { answer(NO); return; }
    NSAlert *alert = [NSAlert new];
    alert.messageText = [NSString stringWithFormat:@"%@ 请求访问以下来源",source.title];
    alert.informativeText = [NSString stringWithFormat:@"%@\n%@",[origins componentsJoinedByString:@"\n"],
        persist ? @"允许将登录状态保存到本机钥匙串" : @"仅本次使用"];
    [alert addButtonWithTitle:@"取消"];
    [alert addButtonWithTitle:@"允许"];
    [alert beginSheetModalForWindow:owner completionHandler:^(NSModalResponse response) {
      answer(response == NSAlertSecondButtonReturn);
    }];
  }];
  // Ad-hoc helpers have no provisioned keychain access group. Never reuse
  // another user's on-disk state or advertise persistence in guest preview.
  [context restrictToMemory];
  return context;
}

static PHDirect *makeContext(NSString *root, NSString *appID, NSString *scope, NSWindow *window) {
  if (![PHProfile(appID)[@"direct"] boolValue]) return nil;
  return makeManifestContext(PHReviewedManifest(root,appID),appID,scope,window);
}
