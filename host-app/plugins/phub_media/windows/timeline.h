#pragma once
#include <algorithm>
#include <cstdint>
#include <string>
#include <vector>
#include <nlohmann/json.hpp>

namespace phub::video {
using Json=nlohmann::json;
inline constexpr char prepId[]="builtin.preparation";
inline constexpr char audioId[]="builtin.audio";
inline constexpr char lightId[]="builtin.brightness";
inline constexpr char brightnessId[]="9febbf088b634dbaed843609ad72f53b56cf2fe2316f7aa45c0fea6d5b4f86bd";
inline std::string Limited(const std::string& text,size_t chars) {
  size_t i=0;
  for (;i<text.size();++i) {
    if ((static_cast<unsigned char>(text[i])&0xc0)==0x80) continue;
    if (!chars) break;
    --chars;
  }
  return text.substr(0,i);
}
inline Json Output(const std::string& id,const std::string& kind,const std::string& name) {
  return {{"id",id},{"kind",kind},{"name",name}};
}
inline Json Source(const std::string& id,const std::string& version="1",const std::string& digest={}) {
  return {{"extension",id},{"version",version},{"digest",digest.empty() ? id : digest}};
}
inline std::string Producer(const Json& row) {
  return row.value("producer",row.at("id").get<std::string>());
}
inline bool RemoveOutput(Json& trace,const std::string& id) {
  if (!trace.is_object()) return false;
  if (id==lightId || id==brightnessId) {
    if (trace.at("values").empty()) return false;
    trace["values"]=Json::array();
    return true;
  }
  if (id==audioId) {
    trace.erase("eventSlot");
    trace.erase("audioUnverified");
    return trace.erase("audioCurves")!=0;
  }
  if (!trace.contains("extensions")) return false;
  auto& list=trace.at("extensions");
  for (auto it=list.begin();it!=list.end();++it) {
    if (Producer(*it)!=id && it->at("id")!=id) continue;
    const auto digest=it->at("id");
    list.erase(it);
    if (trace.contains("failedHooks")) {
      auto& failed=trace.at("failedHooks");
      failed.erase(std::remove(failed.begin(),failed.end(),digest),failed.end());
      if (failed.empty()) trace.erase("failedHooks");
    }
    return true;
  }
  return false;
}

// Preserve unselected producers and the last complete output of failed plugins.
inline void MergeOutputs(Json& trace,const Json& existing,bool frames,bool sound) {
  if (existing.is_object() && existing.at("duration")==trace.at("duration")) {
    if (!frames) trace["values"]=existing.at("values");
    if (!sound && existing.contains("audioCurves")) {
      trace["audioCurves"]=existing.at("audioCurves");
      if (existing.contains("eventSlot")) trace["eventSlot"]=existing.at("eventSlot");
      // Updating another producer must not attribute a legacy recording to
      // the newly fingerprinted media. It remains available for preview.
      if (!existing.contains("fingerprint") || existing.contains("audioUnverified"))
        trace["audioUnverified"]=true;
    }
    if (existing.contains("extensions")) for (const auto& row:existing.at("extensions")) {
      bool replaced=false;
      if (trace.contains("extensions")) for (const auto& item:trace.at("extensions"))
        if (item.at("id")==row.at("id") || Producer(item)==Producer(row)) replaced=true;
      if (!replaced) trace["extensions"].push_back(row);
    }
  }
}

inline bool Identifier(const Json& field) {
  if (!field.is_string()) return false;
  const auto& id=field.get_ref<const std::string&>();
  return !id.empty() && id.size()<=64 && id.find_first_not_of(
      "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-")==id.npos;
}
inline bool CompleteAudio(const Json& doc) {
  if (!doc.contains("duration") || !doc.at("duration").is_number_integer() ||
      doc.at("duration")<1 || doc.at("duration")>86400000 || !doc.contains("audioCurves")) return false;
  const auto count=std::clamp<uint64_t>(doc.at("duration").get<uint64_t>()/500,1,4096);
  const auto& tracks=doc.at("audioCurves");
  if (!tracks.is_array() || tracks.size()!=3) return false;
  for (const auto& curve:tracks) {
    if (!curve.is_array() || curve.size()!=count) return false;
    for (const auto& item:curve) if (!item.is_number() || !(item>=0 && item<=1)) return false;
  }
  return true;
}
inline bool ReusableAudio(const Json& doc,const std::string& fingerprint) {
  return !fingerprint.empty() && doc.contains("fingerprint") && doc.at("fingerprint")==fingerprint &&
         !doc.contains("audioUnverified") && CompleteAudio(doc);
}
inline Json ParseTrace(const std::string& bytes,const std::string& fingerprint) {
  auto doc=Json::parse(bytes,nullptr,false);
  if (!doc.is_object() || (doc.contains("fingerprint") && doc["fingerprint"]!=fingerprint) ||
      !doc["duration"].is_number_unsigned() || doc["duration"]<1 ||
      doc["duration"]>86400000 || !doc["values"].is_array() ||
      doc["values"].size()>8640) return {};
  for (const auto& item:doc["values"])
    if (!item.is_number() || item<0 || item>1) return {};
  if (doc.contains("eventSlot") && doc["eventSlot"]!=0 && doc["eventSlot"]!=1) return {};
  if (doc.contains("audioCurves") && !CompleteAudio(doc)) return {};
  if (doc.contains("failedHooks")) {
    if (!doc["failedHooks"].is_array() || doc["failedHooks"].size()>32) return {};
    for (const auto& v:doc["failedHooks"]) {
      if (!v.is_string()) return {};
      const auto& id=v.get_ref<const std::string&>();
      if (id.size()!=64 || id.find_first_not_of("0123456789abcdef")!=id.npos) return {};
    }
  }
  if (doc.contains("extensions")) {
    auto& list=doc["extensions"];
    if (!list.is_array() || list.size()>32) return {};
    for (auto& item:list) {
      if (!item.is_object() || !item["id"].is_string() || !item["name"].is_string() ||
          item["name"].get_ref<const std::string&>().size()>128 || item["name"]=="") return {};
      auto id=item["id"].get<std::string>();
      if (id.size()!=64 || id.find_first_not_of("0123456789abcdef")!=id.npos ||
          (item.contains("producer") && (!item["producer"].is_string() ||
            item["producer"].get_ref<const std::string&>().rfind("builtin.",0)==0 ||
            !Identifier(item["producer"])))) return {};
      if (item.contains("version") && !Identifier(item["version"])) return {};
      if (item.contains("output")) {
        const auto& spec=item.at("output");
        if (!spec.is_object() || !spec.contains("kind") || !spec.contains("id") || !Identifier(spec.at("id")) ||
            !spec.contains("name") || !spec.at("name").is_string() || !Identifier(item["version"]) ||
            spec.at("name").get_ref<const std::string&>().size()>128) return {};
        auto& kind=spec.at("kind");
        if (kind!="curve") {
          if ((kind!="event" && kind!="summary" && kind!="segment") || !item["rows"].is_array() ||
              item["rows"].size()>10000) return {};
          int64_t last=0;
          for (const auto& row:item["rows"]) {
            if (!row.is_array() || row.size()!=3 || !row[0].is_number_integer() || !row[1].is_number_integer() ||
                row[0]<last || row[1]<=row[0] || row[1]>doc["duration"] || !row[2].is_string() ||
                row[2].get_ref<const std::string&>().size()>1280) return {};
            last=row[1].get<int64_t>();
          }
          continue;
        }
      }
      if (item.contains("labels")) {
        if (!item["labels"].is_object()) return {};
        for (const auto& label:item["labels"])
          if (!label.is_string() || label.get_ref<const std::string&>().size()>240) return {};
      }
      if (!item["values"].is_array() || item["values"].empty() || item["values"].size()>10000) return {};
      for (const auto& v:item["values"]) if (!v.is_number() || v<0 || v>1) return {};
    }
  }
  if (doc["values"].empty() && !doc.contains("audioCurves") &&
      (!doc.contains("extensions") || doc["extensions"].empty())) return {};
  return doc;
}

// The shared tagger uses overlapping 32,000-sample windows at 16 kHz.
// A score can include up to two seconds beyond its nominal bin.
inline constexpr int64_t audioDelayMs=2000;
inline size_t CompletedAudioBins(int64_t end,int64_t duration,size_t count) {
  if (end>=duration) return count;
  if (end<=audioDelayMs || !count) return 0;
  // Inverse of floor(duration * (i + 1) / count) + audioDelayMs.
  return static_cast<size_t>(((end-audioDelayMs+1)*static_cast<int64_t>(count)-1)/duration);
}
inline Json AudioInput(const Json& trace,int64_t end) {
  const auto& audio=trace.at("audioCurves");
  const auto completed=CompletedAudioBins(end,trace.at("duration").get<int64_t>(),audio.at(0).size());
  Json scores=Json::object();
  if (completed) {
    size_t j=0;
    for (auto name:{"activity","voice","whisper"}) scores[name]=audio.at(j++).at(completed-1);
  }
  return scores;
}

// Views point into immutable validated JSON. Only requested rows are materialized.
// A marked event is visible at the *end* of the plugin's input window.
struct Track {
  Json spec,source;
  const Json* rows;
  int64_t duration=0;
  const Json* labels=nullptr;
  bool visibleAtStart=false;
  int64_t delay=0;
  int64_t Boundary(size_t index) const {
    return duration*static_cast<int64_t>(index)/static_cast<int64_t>(rows->size());
  }
  int64_t Available(size_t index) const {
    if (duration) return std::min(duration,Boundary(index+1)+delay);
    return rows->at(index).at(visibleAtStart ? 0 : 1).get<int64_t>();
  }
  Json Describe() const {
    auto info=Output(spec.at("id"),spec.at("kind"),spec.at("name"));
    info["source"]=source;
    info["count"]=rows->size();
    return info;
  }
  Json At(size_t index) const {
    const auto& row=rows->at(index);
    Json result={{"track",spec.at("id")},{"kind",spec.at("kind")},{"source",source},
                 {"availableAtMs",Available(index)}};
    if (duration) {
      result["startMs"]=Boundary(index);
      result["endMs"]=Boundary(index+1);
      result["value"]=row;
      auto key=std::to_string(index);
      if (labels && labels->contains(key)) result["label"]=labels->at(key);
    } else {
      result["startMs"]=row.at(0);
      result["endMs"]=row.at(1);
      result["text"]=Limited(row.at(2).get_ref<const std::string&>(),320);
    }
    return result;
  }
  size_t Lower(int64_t ms) const {
    size_t left=0,right=rows->size();
    while (left<right) {
      const auto mid=left+(right-left)/2;
      if (Available(mid)<ms) left=mid+1;
      else right=mid;
    }
    return left;
  }
  Json Page(int64_t start,int64_t end,size_t offset,size_t limit) const {
    const auto first=Lower(start),upper=Lower(end);
    Json result={{"entries",Json::array()}};
    if (first>=upper || offset>=upper-first) return result;
    const auto begin=first+offset;
    const auto count=std::min(limit,upper-begin);
    auto& entries=result.at("entries");
    for (size_t i=0;i<count;++i) entries.push_back(At(begin+i));
    if (count<upper-begin) result["nextOffset"]=offset+count;
    return result;
  }
};
inline std::vector<Track> Tracks(const Json& notes,const Json& trace) {
  std::vector<Track> tracks;
  auto text=[&](const char* rows,const char* id,const char* kind,const char* name) {
    if (notes.contains(rows)) tracks.push_back({Output(id,kind,name),Source(prepId),&notes.at(rows),
                                               0,nullptr,std::string(id)=="scene.description"});
  };
  text("dialogue","dialogue","segment","对白");
  text("narration","scene.description","segment","画面描述");
  text("summaries","scene.summary","summary","分段摘要");
  if (!trace.is_object()) return tracks;
  auto ms=trace.at("duration").get<int64_t>();
  if (!trace.at("values").empty()) tracks.push_back({Output("brightness","curve","画面亮度"),
      Source(lightId,"1.0.0",brightnessId),&trace.at("values"),ms});
  if (trace.contains("audioCurves")) {
    const char* ids[]={"activity","voice","whisper"};
    const char* names[]={"声音活动","人声","低语"};
    for (size_t i=0;i<3;++i) tracks.push_back({Output(ids[i],"curve",names[i]),Source(audioId),
        &trace.at("audioCurves").at(i),ms,nullptr,false,audioDelayMs});
  }
  if (trace.contains("extensions")) for (const auto& item:trace.at("extensions")) {
    auto digest=item.at("id").get<std::string>();
    auto spec=item.value("output",Output(digest,"curve",item.at("name").get<std::string>()));
    const bool curve=spec.at("kind")=="curve";
    tracks.push_back({spec,Source(Producer(item),item.value("version",std::string("1")),digest),
      &item.at(curve ? "values" : "rows"),curve ? ms : 0,item.contains("labels") ? &item.at("labels") : nullptr});
  }
  return tracks;
}
inline Json Query(const std::vector<Track>& tracks,int64_t start,int64_t end,size_t limit,bool recent=false) {
  struct Match { const Track* track; size_t index; int64_t at; };
  std::vector<Match> rows;
  for (const auto& track:tracks) {
    const auto first=track.Lower(start),upper=track.Lower(end);
    if (first>=upper) continue;
    const auto count=std::min(upper-first,recent && track.duration ? size_t{1} : limit);
    const auto begin=recent ? upper-count : first;
    for (size_t i=begin;i<begin+count;++i) rows.push_back({&track,i,track.Available(i)});
  }
  std::stable_sort(rows.begin(),rows.end(),[](const Match& a,const Match& b){return a.at<b.at;});
  const auto count=std::min(limit,rows.size());
  const auto first=recent ? rows.size()-count : 0;
  Json result=Json::array();
  for (size_t i=first;i<first+count;++i) result.push_back(rows[i].track->At(rows[i].index));
  return result;
}
inline Json Inputs(const Json& notes,const Json& ids,int64_t start,int64_t end) {
  auto tracks=Tracks(notes,Json{});
  tracks.erase(std::remove_if(tracks.begin(),tracks.end(),[&](const Track& t){
    return std::find(ids.begin(),ids.end(),t.spec.at("id"))==ids.end();
  }),tracks.end());
  auto rows=Query(tracks,start==0 ? 0 : start+1,end+1,16);
  // A frame description is visible at its start. Only expose the extent
  // observed by this plugin window; preview retains the original interval.
  for (auto& row:rows) if (row.at("endMs")>end) row["endMs"]=end;
  return rows;
}
inline Json WindowInput(const Json& manifest,const Json& notes,int64_t pos,int64_t end,int64_t duration) {
  Json params{{"durationMs",duration},{"positionMs",pos}};
  if (manifest.value("apiVersion",1)==2) {
    params["endMs"]=end;
    const auto& inputs=manifest.at("inputs");
    if (!inputs.empty()) params["tracks"]=Inputs(notes,inputs,pos,end);
  }
  return params;
}
inline constexpr size_t windowBudget=65000; // Leave space for host-injected hook fields.
inline std::string BoundedWindow(Json& params) {
  auto input=params.dump();
  if (input.size()<=windowBudget || !params.contains("tracks")) return input;
  // Compact JSON arrays have one comma between rows. Account for it and for
  // escaped text exactly, without re-encoding the full RGB frame per removal.
  auto& rows=params.at("tracks");
  size_t count=rows.size(),bytes=input.size();
  while (count && bytes>windowBudget) {
    bytes-=rows.at(--count).dump().size();
    if (count) --bytes;
  }
  rows.erase(rows.begin()+static_cast<ptrdiff_t>(count),rows.end());
  return params.dump();
}
}  // namespace phub::video
