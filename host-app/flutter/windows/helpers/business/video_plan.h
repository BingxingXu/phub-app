#pragma once
#include "host_core.h"
#include "../../../../plugins/phub_media/windows/codec.h"
#include "../../../../plugins/phub_media/windows/timeline.h"
#include "../../../native/voice/speech.h"
#include "../media/policy.h"
#ifdef PHUB_VIDEO_HOOKS
#include "video_hooks.h"
#endif

namespace phub::video {
struct Hook {
  std::string id,code;
  Json meta;
  std::string ProducerId() const { return meta.value("producer",id); }
  Json OutputSpec() const { return meta.value("output",Output(id,"curve",meta.at("name"))); }
  Json InputsList() const { return meta.value("inputs",Json::array()); }
#ifdef PHUB_VIDEO_HOOKS
  static Hook Read(const std::string& source) {
    uint8_t out[2048];
    auto n=phub_hook_describe(reinterpret_cast<const uint8_t*>(source.data()),source.size(),out,sizeof(out));
    media::Require(n && n<=sizeof(out));
    auto info=Json::parse(out,out+n);
    auto digest=info.at("id").get<std::string>();
    auto producer=info.value("producer",digest);
    media::Require(digest!=brightnessId && producer!=brightnessId && producer.rfind("builtin.",0)!=0);
    return {digest,source,std::move(info)};
  }
#endif
};

inline std::string LocalPlan(bool frames,bool sound,std::set<std::string> digests) {
  if (frames) digests.insert(brightnessId);
  std::string plan=sound ? "1" : "0";
  for (const auto& digest:digests) plan+=digest;
  return plan;
}

inline std::string SavedPlan(const std::string& video,const std::string& audio) {
  char buffer[1+64*33+1]{};
  if (!phub_analysis_plan(video.c_str(),audio.c_str(),buffer,sizeof(buffer))) return {};
  return buffer;
}

inline bool ReuseScores(const Hook& hook) {
  // A stateful worker needs every window, including those before interruption.
  return hook.meta.value("apiVersion",1)==1 && hook.meta.at("audio")==false;
}

inline void VerifyAudio(const Json& trace,const std::string& fingerprint,const std::string& expected,
                        const std::string& revision,uint64_t duration=0) {
  media::Require(!expected.empty() && expected==revision && ReusableAudio(trace,fingerprint) &&
                 (!duration || trace.at("duration")==duration),"missing_audio");
}

// SavedPlan already checked the file identities, header and ordered digests.
// A missing or replaced extension cannot inherit a different script's work.
enum class Restore { invalid,local,reuseAudio };
inline Restore RestoreMode(const std::string& plan,const std::vector<Hook>& hooks,bool prepared,bool available) {
  if (plan.empty() || plan=="0" || (plan.size()-1)%64 ||
      (plan[0]!='0' && plan[0]!='1')) return Restore::invalid;
  auto mode=Restore::local;
  for (size_t i=1;i<plan.size();i+=64) {
    const auto digest=plan.substr(i,64);
    if (digest==brightnessId) continue;
    auto it=std::find_if(hooks.begin(),hooks.end(),[&](const Hook& hook){return hook.id==digest;});
    if (it==hooks.end() || it->code.empty() || (!prepared && !it->InputsList().empty()))
      return Restore::invalid;
    if (it->meta.at("audio")==true && plan[0]!='1') {
      if (!available) return Restore::invalid;
      mode=Restore::reuseAudio;
    }
  }
  return mode;
}
inline bool CanRestore(const std::string& plan,const std::vector<Hook>& hooks,bool prepared,bool available=false) {
  return RestoreMode(plan,hooks,prepared,available)!=Restore::invalid;
}
inline void CheckResume(const std::string& saved,const std::string& requested,
                        const std::vector<Hook>& hooks,bool prepared,bool reuse=false) {
  media::Require(saved==requested && RestoreMode(saved,hooks,prepared,reuse)==
                 (reuse ? Restore::reuseAudio : Restore::local),"stale_plan");
}

namespace wire {
inline Map AnalysisJournal(const std::string& plan) {
  if (plan.empty() || plan=="0" || (plan.size()-1)%64 ||
      (plan[0]!='0' && plan[0]!='1')) return {};
  List selected;
  for (size_t i=1;i<plan.size();i+=64) selected.emplace_back(plan.substr(i,64));
  Map row{{V("sound"),V(plan[0]=='1')},{V("plugins"),V(std::move(selected))}};
  return row;
}
template<class T> const T& PlanField(const Map& fields,const std::string& key) {
  const auto it=fields.find(V(key));
  const auto* value=it==fields.end() ? nullptr : std::get_if<T>(&it->second);
  media::Require(value!=nullptr);
  return *value;
}
struct Selection {
  bool frames=false,sound=false,prepare=false,resume=false,reuseAudio=false;
  std::set<std::string> external;
  static Selection Read(const Map& args,const std::vector<Hook>& hooks) {
    using media::Require;
    Selection result;
    Require(!args.count(V("jobId")),"stale_job");
    result.resume=args.count(V("restart")) && !PlanField<bool>(args,"restart");
    result.reuseAudio=args.count(V("reuseAudio")) && PlanField<bool>(args,"reuseAudio");
    if (result.resume)
      Require(!args.count(V("destination")) && !args.count(V("asrDir")),"invalid_plan");
    const auto& list=PlanField<List>(args,"selected");
    Require(!list.empty() && list.size()<=35);
    const auto* pinned=args.count(V("selectedDigests")) ? &PlanField<Map>(args,"selectedDigests") : nullptr;
    bool needsAudio=false;
    for (const auto& value:list) {
      auto id=std::get_if<std::string>(&value);
      Require(id && !id->empty());
      if (*id==prepId) {
        Require(!result.prepare && !result.resume,"invalid_plan");
        result.prepare=true;
      } else if (*id==audioId) {
        Require(!result.sound);
        result.sound=true;
      } else if (*id==lightId || *id==brightnessId) {
        Require(!result.frames);
        result.frames=true;
      } else {
        const Hook* chosen=nullptr;
        for (const auto& hook:hooks) if (*id==hook.ProducerId() || *id==hook.id) {
          Require(!chosen,"grant_changed");
          chosen=&hook;
        }
        Require(chosen && !chosen->code.empty() && result.external.insert(chosen->id).second,"grant_changed");
        if (pinned)
          Require(PlanField<std::string>(*pinned,chosen->ProducerId())==chosen->id,"grant_changed");
        needsAudio|=chosen->meta.at("audio")==true;
      }
    }
    Require(!pinned || pinned->size()==result.external.size(),"grant_changed");
    Require(!result.reuseAudio || (needsAudio && !result.sound),"invalid_plan");
    Require(!needsAudio || result.sound || result.reuseAudio,"missing_audio");
    return result;
  }
};
inline std::string BeginJob(const std::string& key,bool busy,bool prepare,bool analyze,
                            bool resume,bool mailbox) {
  try {
    const auto plan=local::HostCore("videoBegin",{{"id",key},{"busy",busy},{"prepare",prepare},
        {"analyze",analyze},{"resume",resume},{"mailbox",mailbox}});
    media::Require(!plan.at("busy").get<bool>(),"busy");
    return plan.at("jobId").get<std::string>();
  } catch (const local::Failure&) { throw media::Denied{"invalid_plan"}; }
}
inline void CheckJob(const Map& args,const std::string& key,const std::string& jobKey,
                     const std::string& job,bool active,const std::string& action="cancel",
                     bool unified=true,bool preparing=false) {
  auto it=args.find(V("jobId"));
  Json input{{"id",key},{"current",jobKey},{"job",job},{"active",active},{"action",action},
             {"unified",unified},{"stage",preparing ? "prepare" : "analysis"}};
  if (it!=args.end()) {
    auto id=std::get_if<std::string>(&it->second);
    media::Require(id!=nullptr,"stale_job");
    input["jobId"]=*id;
  }
  media::Require(local::HostCore("videoJob",input).at("allow").get<bool>(),"stale_job");
}
}  // namespace wire
}  // namespace phub::video
