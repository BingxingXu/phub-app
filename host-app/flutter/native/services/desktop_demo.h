#pragma once
#include "demo.h"
#include <mutex>
#include <string>

namespace phub_demo {
// A desktop helper owns one Lynx view. JS cannot select an app or a worker.
static std::mutex lock;
static void *page = nullptr;
static bool open(const uint8_t *data, size_t size, const uint8_t *binding, size_t length) {
  std::lock_guard<std::mutex> hold(lock);
  return !page && (page = phub_demo_bind(data, size, binding, length)) != nullptr;
}
static void close() {
  std::lock_guard<std::mutex> hold(lock);
  phub_demo_free(page);
  page = nullptr;
}

template <uint32_t Operation>
static napi_value call(napi_env env, napi_callback_info info) {
  napi_value args[2], receiver, response;
  size_t count = 2, size = 0;
  if (napi_get_cb_info(env, info, &count, args, &receiver, nullptr) != napi_ok ||
      count != 2) return nullptr;
  std::string result(4096, '\0');
  size_t written = 0;
  if (napi_get_value_string_utf8(env, args[0], nullptr, 0, &size) == napi_ok && size && size <= 65536) {
    std::string body(size + 1, '\0');
    size_t actual = 0;
    if (napi_get_value_string_utf8(env, args[0], body.data(), body.size(), &actual) == napi_ok &&
        actual == size) {
      std::lock_guard<std::mutex> hold(lock);
      written = phub_demo_dispatch(page, Operation, reinterpret_cast<const uint8_t*>(body.data()), size,
                                    reinterpret_cast<uint8_t*>(result.data()), result.size());
    }
  }
  if (written) result.resize(written);
  else result = R"({"ok":false,"error":{"code":"permission_denied","message":"Local service denied"}})";
  if (napi_create_string_utf8(env, result.data(), result.size(), &response) == napi_ok)
    napi_call_function(env, receiver, args[1], 1, &response, nullptr);
  return nullptr;
}

static napi_value module(napi_env env, napi_value exports, const char*, void*) {
  auto bind = [&](const char *name, napi_callback cb) {
    napi_value fn;
    return napi_create_function(env, name, NAPI_AUTO_LENGTH, cb, nullptr, &fn) == napi_ok &&
           napi_set_named_property(env, exports, name, fn) == napi_ok;
  };
  return bind("servicesOpen", call<0>) && bind("servicesInvoke", call<1>) &&
         bind("servicesClose", call<2>) && bind("servicesGetInstallation", call<3>) ? exports : nullptr;
}
}
