#pragma once

#include "roles.h"
#include <nlohmann/json.hpp>
#include <algorithm>
#include <regex>
#include <set>

namespace phub::local {
struct ScanLocator {
  std::string path, app, build, proof;

  static ScanLocator Parse(std::string text, std::string origin) {
    if (text.size() > 2048 || text.find('\0') != std::string::npos) throw Failure{"invalid_qr"};
    text.erase(0, text.find_first_not_of(" \r\n\t"));
    text.erase(text.find_last_not_of(" \r\n\t") + 1);
    static const std::regex location(R"(^(https?://[a-zA-Z0-9.-]+(?::[0-9]{1,5})?)(/[^?#]+)$)");
    static const std::string uuid = "([0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12})";
    static const std::regex release("^/distribution/v[12]/apps/" + uuid + "/manifest$");
    static const std::regex preview("^/development/v[12]/apps/" + uuid + "/" + uuid + "/(" + uuid +
        R"(\.[0-9]{1,16}\.[A-Za-z0-9_-]{43}(?:\.(?:[1-9]|1[0-5]))?)/manifest$)");
    std::smatch parts, match;
    if (!std::regex_match(text, parts, location)) throw Failure{"invalid_qr"};
    ScanLocator result;
    result.path = parts[2].str();
    if (std::regex_match(result.path, match, preview)) {
      result.build = match[2].str();
      result.proof = match[3].str();
    } else if (!std::regex_match(result.path, match, release)) throw Failure{"invalid_qr"};
    result.app = match[1].str();
    const auto normalize = [](std::string url) {
      if (!url.empty() && url.back() == '/') url.pop_back();
      for (auto& c : url) if (c >= 'A' && c <= 'Z') c = static_cast<char>(c - 'A' + 'a');
      if (url.size() >= 4 && url.compare(url.size() - 4, 4, ":443") == 0) url.resize(url.size() - 4);
      return url;
    };
    if (normalize(origin) != normalize(parts[1].str())) throw Failure{"wrong_origin"};
    return result;
  }

  // Validate the entry metadata. The caller must match a pinned resource
  // or verify the independent approval before using the bytes.
  std::pair<std::string, int> Entry(const nlohmann::json& m, std::string origin, bool authenticated,
                                    bool web = false) const {
    static const std::regex uuid("[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    const auto release = m.value("releaseId", "");
    const auto version = m.value("buildId", "");
    const auto& files = m.at("files");
    if ((m.at("schemaVersion") != 1 && m.at("schemaVersion") != 2) || m.at("appId") != app ||
        !std::regex_match(release, uuid) || !std::regex_match(version, uuid) ||
        (!build.empty() && (build != release || build != version)) ||
        (!authenticated && (!build.empty() || !m.value("public", false))) ||
        !files.is_array() || files.empty() || files.size() > 256) throw Failure{"invalid_qr"};
    if (!origin.empty() && origin.back() == '/') origin.pop_back();
    if (web) {
      if (!build.empty() || !m.value("public",false) || m.value("artifactType","")!="minigame" ||
          !m.contains("miniGame") || !m.at("miniGame").is_object()) throw Failure{"invalid_qr"};
      const auto& game=m.at("miniGame");
      if (!game.contains("protocol") || game.at("protocol")!=1 ||
          game.value("mode","")!="html" || game.value("renderer","")!="web" ||
          game.value("engine","")!="none" || game.value("deviceOrientation","")!="portrait" ||
          !game.contains("webOnly") || game.at("webOnly")!=true) throw Failure{"invalid_qr"};
    }
    const auto root = build.empty() ? "/distribution/v1/apps/" + app + "/assets/" + release + "/"
        : "/development/v1/apps/" + app + "/" + build + "/" + proof + "/assets/";
    std::set<std::string> paths, urls;
    std::pair<std::string, int> entry;
    for (const auto& file : files) {
      const auto name = file.at("path").get<std::string>();
      const auto url = file.at("url").get<std::string>();
      if (!paths.insert(name).second || !urls.insert(url).second) throw Failure{"invalid_qr"};
      if (name != (web ? "index.html" : "main.lynx.bundle")) continue;
      const auto& bytes = file.at("bytes");
      if (m.at("entrypoint") != name || url != origin + root + name ||
          !bytes.is_number_integer() || bytes <= 0 || bytes > 16 * 1024 * 1024) throw Failure{"invalid_qr"};
      entry = {file.at("sha256").get<std::string>(), bytes.get<int>()};
    }
    if (entry.first.empty()) throw Failure{"unsupported_package"};
    return entry;
  }
};
}  // namespace phub::local
