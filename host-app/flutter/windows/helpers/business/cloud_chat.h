#pragma once
#include "roles.h"
#include "../../../../native/rig-runtime/rig.h"
#include <counter_config.h>
#include <nlohmann/json.hpp>

namespace phub::local {
// Keep private commands local, including counter names from the installed
// distribution. Only the provider receives the model and the two Rig fields.
inline void ValidateGameInput(const std::string& input) {
  if (input.empty() || PhPrivateCommand(input) || input.size()>128*1024) throw Failure{"invalid"};
}

class GameProvider {
  using Json = nlohmann::json;
  const std::atomic<bool>& cancelled;
  const char* route;
  Json target;

  Json Call(Json request) const {
    Check();
    request["route"] = route;
    const auto input = request.dump();
    std::vector<uint8_t> out(4*1024*1024);
    const auto n = phub_provider(reinterpret_cast<const uint8_t*>(input.data()),input.size(),
                                 out.data(),out.size());
    Check();
    if (n<=0 || static_cast<size_t>(n)>out.size()) throw Failure{"failed"};
    auto result = Json::parse(out.data(),out.data()+n);
    if (result.contains("error")) {
      for (auto code : {"unauthorized","rate_limited","provider_unavailable","custom_http",
                        "model","empty_reply","incomplete_stream","cancelled","payment_required","invalid_endpoint"})
        if (result.at("error")==code) throw Failure{code};
      throw Failure{"failed"};
    }
    return result;
  }
 public:
  GameProvider(const std::atomic<bool>& stop,bool cloud) : cancelled(stop),route(cloud?"cloud":"custom") {}
  void Check() const { if (cancelled) throw Failure{"cancelled"}; }
  void Bind(const std::string& url,const std::string& model) {
    target=Call({{"op","attempt"},{"url",url},{"model",model},{"previous",target}});
  }
  bool Refresh(uint32_t status) const {
    return Call({{"op","received"},{"target",target},{"status",status}}).at("refresh").get<bool>();
  }
  Json Body(const std::string& model,const std::string& system,const std::string& input) const {
    ValidateGameInput(input);
    if (model.empty() || system.size()>128*1024) throw Failure{"invalid"};
    auto result=Call({{"op","request"},{"model",model},{"system",system},{"input",input},{"stream",true}});
    if (!result.at("body").is_object()) throw Failure{"failed"};
    return std::move(result.at("body"));
  }
  std::string Response(uint32_t status,const std::string& body) const {
    auto result=Call({{"op","response"},{"status",status},{"body",body}});
    if (status!=200) throw Failure{"failed"};
    return result.at("text").get<std::string>();
  }
};
}  // namespace phub::local
