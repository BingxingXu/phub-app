#pragma once
#include <nlohmann/json.hpp>
#include <algorithm>
#include <string>
#include <vector>

namespace phub::video {
// The page owns episode identity and segment counts. The host owns the
// disclosure boundary, pagination limits, and candidate lifetime.
class TrackPages {
  using J=nlohmann::json;
  struct Track { std::string kind; int count; };
  std::vector<Track> tracks_;
  std::string episode_;
  J output_=J::object();
  size_t remaining_=4*1024*1024-16384;
  int segment_=1, cursor_=0, pages_=0;
  static bool Text(const J& value,size_t limit) {
    if (!value.is_string()) return false;
    const auto& text=value.get_ref<const std::string&>();
    return text.size()<=limit && DisplayText(text);
  }
  static J Cue(const J& row,bool timed) {
    if (!row.contains("text") || !Text(row.at("text"),1280)) return nullptr;
    J item={{"text",row.at("text")}};
    if (timed) {
      if (!row.contains("from") || !row.at("from").is_number() ||
          row.at("from")<0 || row.at("from")>=86400) return nullptr;
      item["from"]=row.at("from");
      if (row.contains("to") && row.at("to").is_number() && row.at("to")>row.at("from") &&
          row.at("to")<=86400) item["to"]=row.at("to");
    }
    return item;
  }
 public:
  static bool DisplayText(const std::string& text) {
    auto first=text.find_first_not_of(" \t\r\n\v\f");
    if (first==text.npos || text.compare(first,2,"//")==0 ||
        text.find("://")!=text.npos || text.find('\0')!=text.npos) return false;
    std::string lower=text;
    for (char& c:lower) if (c>='A' && c<='Z') c=static_cast<char>(c+('a'-'A'));
    return lower.find("access_token=")==lower.npos;
  }

  // Cached sidecars can predate the current page contract. Rebuild display
  // fields before looking up a title or selecting a time window for the model.
  static J Sanitize(const J& data,bool preview=false) {
    J out=J::object();
    if (data.contains("video") && data.at("video").is_object()) {
      const auto& video=data.at("video");
      out["video"]=J::object();
      for (auto name:{"title","description","author","part"})
        if (video.contains(name) && Text(video.at(name),880)) out["video"][name]=video.at(name);
    }
    for (const std::string name:{"comments","danmaku","subtitles"}) {
      if (!data.contains(name) || !data.at(name).is_array()) continue;
      auto& rows=out[name]=J::array();
      for (const auto& row:data.at(name)) {
        auto item=Cue(row,name!="comments");
        if (!item.is_null()) rows.push_back(std::move(item));
        if ((preview || name=="comments") && rows.size()>=8) break;
      }
    }
    if (!preview && data.contains("trackStatus")) {
      const auto& status=data.at("trackStatus");
      for (auto kind:{"subtitles","danmaku"}) {
        if (!status.contains(kind)) continue;
        const auto& state=status.at(kind);
        if (state=="ready" || state=="empty" || state=="partial" || state=="login_required")
          out["trackStatus"][kind]=state;
      }
    }
    return out;
  }

  bool Start(const J& data,const std::string& episode,bool prepare) {
    *this=TrackPages{};
    if (episode.empty() || !data.contains("video") || !data.at("video").is_object() ||
        !data.contains("status") || !data.at("status").is_object() ||
        data.at("status").value("video","")!="ready") return false;
    const auto& video=data.at("video");
    if (video.value("episode","")!=episode) return false;
    episode_=episode;
    output_=Sanitize(data,true);
    if (output_.dump().size()>16384) return false;
    if (prepare && data.contains("trackSegments")) {
      const auto& counts=data.at("trackSegments");
      for (auto kind:{"danmaku","subtitles"}) {
        if (counts.contains(kind) && counts.at(kind).is_number_unsigned() &&
            counts.at(kind)>0 && counts.at(kind)<=240) tracks_.push_back({kind,counts.at(kind).get<int>()});
      }
    }
    return true;
  }
  bool Pending() const { return !tracks_.empty(); }
  J Arguments() const { return {{"kind",tracks_.back().kind},{"segment",segment_},{"cursor",cursor_}}; }
  bool Append(const J& page) {
    if (!Pending()) return false;
    const auto& track=tracks_.back();
    if (page.contains("error")) {
      output_["trackStatus"][track.kind]=page.at("error")=="login_required" ? "login_required" : "partial";
    } else {
      if (page.value("episode","")!=episode_ || !page.contains("rows") || !page.at("rows").is_array() ||
          !page.contains("next") || !page.at("next").is_number_unsigned()) return false;
      const auto& rows=page.at("rows");
      if (rows.size()>512 || (page.at("next")!=0 && (rows.empty() || page.at("next")!=cursor_+rows.size()))) return false;
      if (segment_==1 && cursor_==0) output_[track.kind]=J::array();
      auto& saved=output_[track.kind];
      for (const auto& row:rows) {
        auto item=Cue(row,true);
        if (item.is_null()) continue;
        const auto bytes=item.dump().size()+1;
        if (bytes>remaining_) { remaining_=0; break; }
        remaining_-=bytes;
        saved.push_back(std::move(item));
      }
      cursor_=page.at("next").get<int>();
      if (remaining_ && ++pages_<1024) {
        if (cursor_ || ++segment_<=track.count) return true;
        output_["trackStatus"][track.kind]=saved.empty() ? "empty" : "ready";
      } else {
        output_["trackStatus"][track.kind]="partial";
        tracks_.clear();
        return true;
      }
    }
    tracks_.pop_back();
    segment_=1;
    cursor_=0;
    return true;
  }
  std::string Finish() const { return output_.dump(); }
};
}  // namespace phub::video
