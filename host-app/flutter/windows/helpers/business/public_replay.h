#pragma once
#include "../packages.h"
#include <nlohmann/json.hpp>

namespace phub::local {
// Projection is shared by history and the replay reader. Never dump a record
// or its result as text, even when optional presentation fields are absent.
class PublicReplay {
  using J = nlohmann::json;
  // Only the reviewed format is decoded here. Event strings are data, never
  // expressions. No caller can select fields from the active session.
  static const J* Format(const std::string& app) {
    static const auto formats=[]{
      std::map<std::string,J> parsed;
      for (const auto& [name,text]:packages::replayFormats) parsed.emplace(name,J::parse(text));
      return parsed;
    }();
    const auto it=formats.find(app);
    return it==formats.end() ? nullptr : &it->second;
  }
  static bool Append(std::string& out,const std::string& text,const std::string& separator="") {
    if (text.empty() || text.find('\0')!=text.npos || out.size()+text.size()+separator.size()>8192) return false;
    if (!out.empty()) out+=separator;
    out+=text;
    return true;
  }
  static std::string Read(const J& event,const std::string& key,const std::string& join="") {
    const auto dot=key.find('.');
    const auto node=event.find(key.substr(0,dot));
    if (node==event.end()) return {};
    if (dot!=key.npos) return Read(*node,key.substr(dot+1),join);
    if (node->is_string()) return Field(event,key.c_str(),"");
    if (node->is_number_integer()) return node->dump();
    std::string value;
    if (node->is_array() && node->size()<=256 && !join.empty()) {
      for (const auto& item:*node)
        if (!item.is_string() || !Append(value,item.get_ref<const std::string&>(),join)) return {};
    }
    return value;
  }
  static std::string Render(const J& format,const J& steps,int index) {
    std::string text;
    for (const auto& line:format.at("lines")) {
      std::string part;
      for (const auto& token:line) {
        if (token.is_string()) {
          if (!Append(part,token.get_ref<const std::string&>())) return {};
          continue;
        }
        const auto key=token.at("field").get<std::string>();
        const auto join=token.value("join","");
        std::string value;
        if (token.value("history",false)) {
          if (index>=256) return {};
          for (int i=0;i<=index;++i) {
            const auto one=Read(steps.at(i),key);
            if (!one.empty() && !Append(value,one,join)) return {};
          }
        } else value=Read(steps.at(index),key,join);
        if (value.empty()) { part.clear(); break; }
        if (!Append(part,value)) return {};
      }
      if (!part.empty() && !Append(text,part,"\n")) return {};
    }
    return text;
  }
 public:
  static std::string Field(const J& event, const char* key, const std::string& fallback) {
    if (!event.contains(key) || !event.at(key).is_string()) return fallback;
    const auto& text = event.at(key).get_ref<const std::string&>();
    return !text.empty() && text.size()<=8192 && text.find('\0')==text.npos ? text : fallback;
  }
  static std::string Describe(const std::string& app, const J& row, int index) {
    const auto& steps = row.at("steps");
    const auto& result = row.at("result");
    const auto* format=Format(app);
    auto summary=Field(result,"summary","");
    if (format && !result.contains("summary")) {
      for (const auto& key:format->at("result")) {
        const auto field=Read(result,key.get_ref<const std::string&>());
        if (!field.empty() && !Append(summary,field,"\n\n")) { summary.clear(); break; }
      }
    }
    if (summary.empty()) summary=Field(result,"label","已完成");
    if (index == static_cast<int>(steps.size())) return summary;
    const auto& event = steps.at(index);
    if (format && !event.contains("summary") && !event.contains("result")) {
      const auto rendered=Render(*format,steps,index);
      if (!rendered.empty()) return rendered;
    }
    return Field(event,"summary",event.contains("result") ? summary : "第 " + std::to_string(index+1) + " 步");
  }
  static bool Highlight(const std::string& app, const J& event) {
    if (event.contains("highlight")) return event.at("highlight")==true;
    const auto* format=Format(app);
    return format && !event.contains("summary") && !event.contains("result") &&
           !Read(event,format->at("highlight").get_ref<const std::string&>()).empty();
  }
};
}  // namespace phub::local
