#pragma once
#include <flutter/encodable_value.h>
#include <nlohmann/json.hpp>

namespace phub::video::wire {
using V=flutter::EncodableValue;
using Map=flutter::EncodableMap;
using List=flutter::EncodableList;
inline V Encode(const nlohmann::json& value) {
  if (value.is_object()) {
    Map out;
    for (const auto& item:value.items()) out.emplace(V(item.key()),Encode(item.value()));
    return V(std::move(out));
  }
  if (value.is_array()) {
    List out;
    for (const auto& item:value) out.push_back(Encode(item));
    return V(std::move(out));
  }
  if (value.is_string()) return V(value.get<std::string>());
  if (value.is_number_integer()) return V(value.get<int64_t>());
  if (value.is_number_float()) return V(value.get<double>());
  if (value.is_boolean()) return V(value.get<bool>());
  return V();
}
inline int64_t Number(const Map& args,const char* key) {
  const auto& value=args.at(V(key));
  if (auto n=std::get_if<int32_t>(&value)) return *n;
  return std::get<int64_t>(value);
}
inline std::string Field(const Map& args,const char* key) {
  return std::get<std::string>(args.at(V(key)));
}
}  // namespace phub::video::wire
