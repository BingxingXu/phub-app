#pragma once
#include "policy.h"
#include <nlohmann/json.hpp>
#include <charconv>
#include <algorithm>
#include <cctype>

namespace phub::media {
namespace projection {
using J=nlohmann::json;
inline void CheckSecrets(const std::string& text, const Jar& cookies) {
  for (const auto& c:cookies)
    Require(c.value.size()<8 || text.find(c.value)==text.npos,"invalid_response");
}
// A public integer account ID may also be set as a cookie. It is public
// only in a typed ID field, never in a URL or free-form text.
inline void CheckOutput(const J& out,const Jar& cookies,const std::string& field={}) {
  if (out.is_structured()) {
    for (const auto& [key,item]:out.items()) CheckOutput(item,cookies,key);
    return;
  }
  const auto value=out.is_string() ? out.get<std::string>() : out.dump();
  for (const auto& cookie:cookies) {
    if (cookie.value.size()<8 || value.find(cookie.value)==value.npos) continue;
    auto name=cookie.name;
    for (auto& c:name) c=static_cast<char>(std::tolower(static_cast<unsigned char>(c)));
    const auto ends=[&](const std::string& suffix) {
      return name.size()>=suffix.size() && name.compare(name.size()-suffix.size(),suffix.size(),suffix)==0;
    };
    Require((ends("userid") || ends("user_id")) && out.is_number_unsigned() &&
            (field=="mid" || field=="uid" || field=="userId" || field=="user_id") &&
            value==cookie.value && value.size()<=16,"invalid_response");
  }
}
inline std::string Decode(const std::string& raw) {
  std::string out;
  for (size_t i=0;i<raw.size();++i) {
    if (raw[i]!='%') { out+=raw[i]; continue; }
    Require(i+2<raw.size(),"invalid_response");
    unsigned value=0;
    const auto* end=raw.data()+i+3;
    const auto parsed=std::from_chars(end-2,end,value,16);
    Require(parsed.ec==std::errc{} && parsed.ptr==end,"invalid_response");
    out+=static_cast<char>(value);
    i+=2;
  }
  return out;
}
inline J Filter(const J& input,const Origins& keys,int depth=0) {
  Require(depth<=12,"invalid_response");
  if (input.is_array()) {
    J rows=J::array();
    for (const auto& item:input) rows.push_back(Filter(item,keys,depth+1));
    return rows;
  }
  if (!input.is_object()) return input;
  J out=J::object();
  for (const auto& [key,value]:input.items())
    if (keys.count(key)) out[key]=Filter(value,keys,depth+1);
  return out;
}
using Bind=std::function<J(const Url&)>;
inline J Select(const J& source,const Origins& fields,const std::string& prefix,
                const std::string& resource,const Jar& cookies,const Bind& bind) {
  if (source.is_null()) return nullptr;
  if (source.is_array()) {
    Require(source.size()<=256,"invalid_response");
    J rows=J::array();
    for (const auto& row:source) {
      Require(row.is_object(),"invalid_response");
      rows.push_back(Select(row,fields,prefix,resource,cookies,bind));
    }
    return rows;
  }
  Require(source.is_object(),"invalid_response");
  J out=J::object();
  for (const auto& [key,value]:source.items()) {
    if (key.empty() || key.find('.')!=key.npos) continue;
    auto path=prefix+key;
    if (fields.count(path)) {
      Require(value.is_primitive(),"invalid_response");
      if (path!=resource) { out[key]=value; continue; }
      if (!value.is_string()) continue;
      auto link=value.get<std::string>();
      if (link.rfind("//",0)==0) link="https:"+link;
      Url url;
      try { url=Parse(link); } catch (const Denied&) { continue; }
      CheckSecrets(link,cookies);
      CheckSecrets(Decode(link),cookies);
      auto ref=bind(url);
      if (!ref.is_null()) out[key]=std::move(ref);
    } else if (std::any_of(fields.begin(),fields.end(),[&](const auto& f){return f.rfind(path+".",0)==0;})) {
      out[key]=Select(value,fields,path+".",resource,cookies,bind);
    }
  }
  return out;
}
// JS may only narrow a reviewed projection. Signed links have no plain-text
// fallback, even when the caller omits resourceField or selects a parent.
inline std::string Project(const J& policy,const J& options,const std::string& raw,
                           const Jar& cookies,const Bind& bind) {
  const auto input=J::parse(raw);
  Require(input.is_object(),"invalid_response");
  J out;
  if (policy.contains("fields")) {
    const auto allowed=policy.at("fields").get<Origins>();
    const auto& requested=options.at("responseFields");
    Require(requested.is_array() && !requested.empty() && requested.size()<=16);
    const auto fields=requested.get<Origins>();
    for (const auto& field:fields) Require(allowed.count(field));
    const auto resource=policy.value("resourceField",std::string{});
    Require(options.value("resourceField",std::string{})==(fields.count(resource) ? resource : ""));
    out=Select(input,fields,"",resource,cookies,bind);
  } else {
    Require(!options.contains("responseFields") && !options.contains("resourceField"));
    Require(input.at("code").is_number_integer(),"invalid_response");
    out={{"code",input.at("code")}};
    if (input.at("code")==0) {
      const auto& data=input.at("data");
      if (policy.contains("link")) {
        const auto key=policy.at("nonce").get<std::string>();
        const auto link=policy.at("link").get<std::string>();
        const auto nonce=data.at(key).get<std::string>();
        const auto url=data.at(link).get<std::string>();
        Require(policy.at("origins").get<Origins>().count(Parse(url).Origin()) &&
            nonce.size()>=8 && nonce.size()<=128 && nonce.find_first_not_of(
              "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_-")==nonce.npos &&
            url.find(key+"="+nonce)!=url.npos,"invalid_response");
        out["data"]={{key,nonce},{link,url}};
      } else out["data"]=Filter(data,policy.at("keys").get<Origins>());
    }
  }
  CheckOutput(out,cookies);
  return out.dump();
}
}  // namespace projection
}  // namespace phub::media
