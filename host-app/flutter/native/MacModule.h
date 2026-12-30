#pragma once
#import "apple/PHDesktopPetMenu.h"
#import <Cocoa/Cocoa.h>
#include <fstream>
#if PHUB_TABLES
#import <CommonCrypto/CommonDigest.h>
#endif
#include <unistd.h>
#include "lynx_env.h"
#include "lynx_view.h"
#include "third_party/weak-node-api/headers/weak_napi_defines.h"

using namespace lynx::pub;
#ifdef PHUB_SERVICE_DEMO
#include "services/desktop_demo.h"
#endif

// Only native status, validated numeric progress and approved HTTPS origins cross this pipe.
static FILE *statusPipe = stdout;
static void report(const char *event) {
  fprintf(statusPipe, "PHUB %s\n", event);
  fflush(statusPipe);
}

class Client final : public LynxViewClient {
  bool direct_;
 public:
  explicit Client(bool hasDirect) : direct_(hasDirect) {}
  void OnFirstScreen() override { report("firstScreen"); }
  void OnLoadSuccess() override {
    report("loaded");
    if (direct_) report("bridge ready");
  }
  void OnReceivedError(int code, const char *message) override {
    fprintf(stderr, "Lynx error %d\n", code);
    report(("error " + std::to_string(code)).c_str());
  }
};

// Each method has its own native callback. Do not depend on the lifetime
// of callback data passed through the desktop SDK's Weak Node-API wrapper.
struct Method {
  const char *name;
  size_t argc;
  const char *response;
};

static constexpr Method intro{"gameIntro", 2, "off"};
static constexpr Method navigation{"setNavigationBarColor", 3, R"({"ok":true})"};
static constexpr const char *noAccess = R"({"ok":false,"error":{"code":"unavailable","message":"此窗口不支持该操作。"}})";
static constexpr Method storage{"storageGet", 2, noAccess};
static constexpr Method storageSet{"storageSet", 3, noAccess};
static constexpr Method storageInfo{"storageInfo", 1, noAccess};
static constexpr Method storageRemove{"storageRemove", 2, noAccess};
static constexpr Method storageClear{"storageClear", 1, noAccess};
static constexpr Method agentSession{"agentSession", 3, noAccess};
static constexpr Method rigTask{"rig", 2, noAccess};
static constexpr Method imageStudio{"openImageStudio", 2, noAccess};
static constexpr Method recentProgress{"recentProgress", 2, noAccess};
static constexpr Method agentPlay{"agentPlay", 2, noAccess};
static constexpr Method agentCompanion{"agentCompanion", 3, noAccess};
// Offline pages have no native tool channel.
static constexpr Method page{"pageCapability", 3, R"({"ok":true,"active":false})"};
static constexpr Method permissions{"showPermissions", 1, noAccess};
static constexpr Method network{
    "authorizeService", 2,
    R"({"ok":false,"error":{"code":"unavailable","message":"桌面演示版未开启网络连接。"}})"};

template <const Method &method>
static napi_value hostCall(napi_env env, napi_callback_info info) {
  napi_value args[method.argc], receiver, result;
  size_t count = method.argc;
  if (napi_get_cb_info(env, info, &count, args, &receiver, nullptr) != napi_ok ||
      count != method.argc) return nullptr;
  if constexpr (&method == &navigation) {
    char color[16] = {};
    if (napi_get_value_string_utf8(env, args[0], color, sizeof(color), nullptr) == napi_ok) {
      BOOL dark = !strcasecmp(color, "#0B1018");
      dispatch_async(dispatch_get_main_queue(), ^{
        NSApp.appearance = [NSAppearance appearanceNamed:dark ? NSAppearanceNameDarkAqua : NSAppearanceNameAqua];
      });
    }
  }
  const char *response = method.response;
  if constexpr (&method == &page) {
    char op[32] = {};
    if (napi_get_value_string_utf8(env, args[0], op, sizeof(op), nullptr) != napi_ok ||
        strcmp(op, "register")) {
      response = R"({"ok":false,"error":{"code":"unavailable","message":"演示版未开启角色陪伴。"}})";
    }
  }
  if (napi_create_string_utf8(env, response, NAPI_AUTO_LENGTH, &result) == napi_ok &&
      napi_call_function(env, receiver, args[count-1], 1, &result, nullptr) == napi_ok) {
    report(("bridge " + std::string(method.name)).c_str());
  } else {
    report("error callback");
  }
  return nullptr;
}

#include "apple/MacBridge.h"
#include "apple/PHLynxApproval.h"

static constexpr Method prepareImage{"prepareImage",3,network.response};
static constexpr Method releaseImage{"releaseImage",2,network.response};
static constexpr Method getNetworkSupport{"getNetworkSupport", 1, network.response};
static constexpr Method getVideoSupport{"getVideoSupport", 1, network.response};
static constexpr Method createNetworkSession{"createNetworkSession", 3, network.response};
static constexpr Method request{"request", 2, network.response};
static constexpr Method requestWithOptions{"requestWithOptions", 3, network.response};
static constexpr Method cancelRequest{"cancelRequest", 2, network.response};
static constexpr Method clearNetworkSession{"clearNetworkSession", 2, network.response};

static napi_value createHost(napi_env env, napi_value exports, const char *, void *) {
  auto bind = [&](const Method &method, napi_callback callback) {
    napi_value fn;
    return napi_create_function(env, method.name, NAPI_AUTO_LENGTH, callback, nullptr, &fn) == napi_ok &&
           napi_set_named_property(env, exports, method.name, fn) == napi_ok;
  };
  if (PHUB_APPLE_DIRECT_PREVIEW && direct &&
      (!bind(prepareImage,directCall<prepareImage>) || !bind(releaseImage,directCall<releaseImage>))) return nullptr;
  if (!bind(intro, hostCall<intro>) || !bind(navigation, hostCall<navigation>) ||
      !bind(page, directCall<page>) || !bind(permissions, directCall<permissions,true>) ||
      !bind(storage, directCall<storage,true>) || !bind(storageSet, directCall<storageSet,true>) ||
      !bind(storageInfo, directCall<storageInfo,true>) || !bind(storageRemove, directCall<storageRemove,true>) ||
      !bind(storageClear, directCall<storageClear,true>) || !bind(agentPlay, directCall<agentPlay,true>) ||
      !bind(rigTask, directCall<rigTask,true>) ||
      !bind(imageStudio, directCall<imageStudio,true>) ||
      !bind(recentProgress, directCall<recentProgress,true>) ||
      !bind(agentSession, directCall<agentSession,true>) ||
      !bind(agentCompanion, directCall<agentCompanion,true>) ||
      !bind(network, PHUB_APPLE_DIRECT_PREVIEW ? directCall<network> : hostCall<network>) ||
      !bind(getNetworkSupport, PHUB_APPLE_DIRECT_PREVIEW ? directCall<getNetworkSupport> : hostCall<getNetworkSupport>) ||
      !bind(getVideoSupport, PHUB_APPLE_DIRECT_PREVIEW ? directCall<getVideoSupport> : hostCall<getVideoSupport>) ||
      !bind(createNetworkSession, PHUB_APPLE_DIRECT_PREVIEW ? directCall<createNetworkSession> : hostCall<createNetworkSession>) ||
      !bind(request, PHUB_APPLE_DIRECT_PREVIEW ? directCall<request> : hostCall<request>) ||
      !bind(requestWithOptions, PHUB_APPLE_DIRECT_PREVIEW ? directCall<requestWithOptions> : hostCall<requestWithOptions>) ||
      !bind(cancelRequest, PHUB_APPLE_DIRECT_PREVIEW ? directCall<cancelRequest> : hostCall<cancelRequest>) ||
      !bind(clearNetworkSession, PHUB_APPLE_DIRECT_PREVIEW ? directCall<clearNetworkSession> : hostCall<clearNetworkSession>)) {
    report("error bridge");
    return nullptr;
  }
  return exports;
}

