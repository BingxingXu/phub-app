#pragma once

#include "http.h"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <utility>

namespace phub::media {
// Menu metadata is the only part of a quality request exposed to Win32.
// A resolved source must still pass Bridge::OpenTracks before it can play.
struct QualityMenu {
  using Options = std::vector<std::pair<std::string,std::string>>;
  Options options;
  std::string current;

  bool Contains(const std::string& id) const {
    return std::any_of(options.begin(),options.end(),[&](const auto& item){ return item.first==id; });
  }
  static bool Label(const std::string& label) {
    // JSON parsing already validated UTF-8. Count UTF-16 units as in the SDK.
    size_t units=0;
    bool text=false;
    for (size_t i=0;i<label.size();) {
      unsigned ch=static_cast<unsigned char>(label[i++]);
      if (ch>=0xc0) {
        int remaining=ch<0xe0 ? 1 : ch<0xf0 ? 2 : 3;
        ch&=0x7f>>(remaining+1);
        while (remaining--) ch=(ch<<6)|(label.at(i++)&63);
      }
      if (ch<32 || (ch>=127 && ch<=159)) return false;
      units+=ch>0xffff ? 2 : 1;
      if (ch!=32 && ch!=160 && ch!=0x1680 && !(ch>=0x2000 && ch<=0x200a) &&
          ch!=0x2028 && ch!=0x2029 && ch!=0x202f && ch!=0x205f && ch!=0x3000 && ch!=0xfeff) text=true;
    }
    return text && units<=32;
  }
  static QualityMenu Parse(const std::string& raw) {
    if (raw.empty() || raw.size()>16384) return {};
    const auto data=nlohmann::json::parse(raw,nullptr,false);
    if (!data.is_object() || !data.contains("options") || !data.contains("current") ||
        !data.at("current").is_string()) return {};
    const auto& list=data.at("options");
    if (!list.is_array() || list.empty() || list.size()>32) return {};
    QualityMenu result;
    result.current=data.at("current").get<std::string>();
    for (const auto& item:list) {
      if (!item.contains("id") || !item.contains("label") ||
          !item.at("id").is_string() || !item.at("label").is_string()) return {};
      auto id=item.at("id").get<std::string>(),label=item.at("label").get<std::string>();
      if (id.empty() || id.size()>64 || id=="auto" || result.Contains(id) || !Label(label) ||
          id.find_first_not_of("abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_-")!=id.npos) return {};
      result.options.emplace_back(std::move(id),std::move(label));
    }
    return result.Contains(result.current) ? result : QualityMenu{};
  }
  std::string List() const {
    auto list=nlohmann::json::array();
    for (const auto& item:options) list.push_back({{"id",item.first},{"label",item.second}});
    return nlohmann::json{{"options",list},{"current",current.empty() ? nlohmann::json(nullptr) : nlohmann::json(current)}}.dump();
  }
};

struct QualitySource {
  std::string src,sources,tracks;
  static QualitySource Resolve(const nlohmann::json& request) {
    QualitySource next{request.at("src").get<std::string>(),{},{}};
    Require(!next.src.empty() && !(request.contains("mediaSources") && request.contains("mediaTracks")));
    if (request.contains("mediaSources")) next.sources=request.at("mediaSources").get<std::string>();
    else if (request.contains("mediaTracks")) next.tracks=request.at("mediaTracks").get<std::string>();
    else next.sources=nlohmann::json::array({{{"src",next.src}}}).dump();
    Require(!next.sources.empty() || !next.tracks.empty());
    return next;
  }
};

class QualityRequest {
  std::string token_;
 public:
  std::string target;
  bool Preparing() const { return !target.empty() && token_.empty(); }
  std::string Begin(const std::string& id) {
    Require(!Preparing(),"busy");
    token_=NewHandle().substr(3); // fresh random value, never a session handle
    target=id;
    return token_;
  }
  bool Take(const std::string& token) {
    if (token_.empty() || token!=token_) return false;
    token_.clear();
    return true;
  }
  void Cancel() { token_.clear(); target.clear(); }
};

inline std::string QualityError(const std::string& reason) {
  static const std::set<std::string> codes={"timeout","video_error","network_error","invalid_url",
    "invalid_value","host_not_allowed","blocked_address","unavailable","session_revoked","consent_required",
    "not_declared","closed","background"};
  return codes.count(reason) ? reason : "video_error";
}
}  // namespace phub::media
