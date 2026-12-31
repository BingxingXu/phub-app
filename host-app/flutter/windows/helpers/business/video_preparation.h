#pragma once
#include "video_analysis.h"
#include "../track_pages.h"
#include "account.h"
#include "storage.h"
#include <mutex>
#include <map>
#include <filesystem>
#include <fstream>

namespace phub::video {
using media::Require;

inline void ValidateNotes(const Json& notes) {
  const auto duration=notes.value("duration",int64_t{86400000});
  Require(duration>0 && duration<=86400000);
  for (auto name:{"narration","dialogue","summaries"}) {
    if (std::string(name)=="summaries" && !notes.contains(name)) continue;
    const auto& rows=notes.at(name);
    Require(rows.is_array() && rows.size()<=500000);
    int last=0;
    for (const auto& row:rows) {
      Require(row.is_array() && row.size()==3 && row[0].is_number_integer() && row[1].is_number_integer() &&
          row[0]>=last && row[1]>row[0] && row[1]<=duration && row[2].is_string() && row[2]!="");
      last=row[1].get<int>();
    }
  }
  Require(!notes.at("narration").empty());
}

class Preparation {
  std::string owner_,revision_;
  const bool invalidatePlan_;
  std::mutex mutex_;
  std::atomic<bool> cancelled_{false};

  std::string stage_="正在准备";
  Json dialogue_;
  PrepTrack* picture_=nullptr;
  int start_=0,end_=0;
  std::vector<std::string> images_;

  void Stage(std::string value) {
    std::lock_guard<std::mutex> lock(mutex_);
    Require(!cancelled_);
    stage_=std::move(value);
  }
  local::CustomModel Endpoint() {
    auto config=local::CustomModel::Load(owner_);
    Require(!cancelled_ && !revision_.empty() && config.revision==revision_ &&
            (!local::LoginConfigured() || local::RestoreAccount().owner==owner_));
    return config;
  }
  Json Shots() {
    Json cuts=Json::array({0});
    int last=0,count=0;
    BYTE prior[800]{};
    picture_->Read(start_,end_,cancelled_,[&](LONGLONG t,BYTE* data,DWORD) {
      if (t<int64_t(start_)*10000) return false;
      Require(++count<=8000);
      int diff=0;
      for (UINT32 i=0;i<800;++i) {
        auto p=picture_->Pixel(data,i%40,i/40,40,20);
        int light=(77*p[2]+150*p[1]+29*p[0])>>8;
        diff+=std::abs(light-prior[i]);
        prior[i]=static_cast<BYTE>(light);
      }
      int at=static_cast<int>(t/10000)-start_;
      if (count>1 && at-last>=300 && diff>33*800) cuts.push_back(last=at);
      return false;
    });
    Require(count>0);
    return cuts;
  }
  std::string Exchange(const Json& request) {
    Require(!cancelled_);
    if (request.at("op")=="videoFrames") {
      const auto& picks=request.at("picks");
      Require(images_.empty() && picks.is_array() && !picks.empty() && picks.size()<=18);
      std::map<int,UINT32> wanted;
      for (const auto& p:picks) {
        int at=p.at(0).get<int>(),width=p.at(1).get<int>();
        Require(at>=0 && at<end_-start_ && (width==448 || width==832));
        wanted[at]=static_cast<UINT32>(width);
      }
      Json times=Json::array();
      // A single sequential decode also handles picks near the last frame.
      int prior=-1;
      std::string tail;
      picture_->Read(start_,end_,cancelled_,[&](LONGLONG t,BYTE* data,DWORD) {
        int at=static_cast<int>(t/10000)-start_;
        if (at<0 || at<=prior) return false;
        auto next=wanted.begin();
        if (at>=next->first) {
          images_.push_back(picture_->Image(data,next->second));
          times.push_back(at);
          wanted.erase(next);
          tail.clear();
        } else if (end_-start_-at<=120) {
          tail=picture_->Image(data,next->second);
        }
        prior=at;
        return wanted.empty();
      });
      if (!tail.empty()) { times.push_back(prior); images_.push_back(std::move(tail)); }
      Require(!times.empty());
      return Json{{"times",times}}.dump();
    }
    Require(request.at("op")=="videoModel");
    auto body=request.at("body");
    const auto& labels=request.at("labels");
    Require(labels.is_array() && labels.size()==images_.size());
    if (!images_.empty()) {
      Json parts=Json::array();
      for (size_t i=0;i<images_.size();++i) {
        parts.push_back({{"type","text"},{"text",labels.at(i)}});
        parts.push_back({{"type","image_url"},{"image_url",{{"url",std::move(images_[i])}}}});
      }
      body.at("messages").push_back({{"role","user"},{"content",std::move(parts)}});
    }
    auto payload=body.dump();
    return Endpoint().Video(payload,cancelled_);
  }
  static ptrdiff_t Invoke(void* ctx,const uint8_t* p,size_t n,uint8_t* out,size_t capacity) {
    try {
      auto& job=*static_cast<Preparation*>(ctx);
      auto reply=job.Exchange(Json::parse(p,p+n));
      Require(!job.cancelled_ && reply.size()<=capacity);
      memcpy(out,reply.data(),reply.size());
      return static_cast<ptrdiff_t>(reply.size());
    } catch (...) { return -1; }
  }

  static Json Background(const std::wstring& path) {
    web::Handle file(CreateFileW((path+L".background").c_str(),GENERIC_READ,FILE_SHARE_READ,
                                nullptr,OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr));
    auto size=Size(file.Get());
    if (!size || size>4*1024*1024) return Json::object();
    std::string bytes(static_cast<size_t>(size),'\0');
    DWORD n=0;
    if (!ReadFile(file.Get(),bytes.data(),static_cast<DWORD>(size),&n,nullptr) || n!=size)
      return Json::object();
    auto info=Json::parse(bytes,nullptr,false);
    return TrackPages::Sanitize(info);
  }

  static Json Window(const Json& data,int start,int end) {
    Json out=Json::object();
    for (auto name:{"video","comments","trackStatus"})
      if (data.contains(name)) out[name]=data.at(name);
    if (out.dump().size()>16384) return Json::object();
    for (auto name:{"subtitles","danmaku"}) {
      if (!data.contains(name) || !data.at(name).is_array()) continue;
      auto& rows=out[name]=Json::array();
      size_t budget=8192;
      for (const auto& row:data.at(name)) {
        if (!row.contains("from") || !row.at("from").is_number()) continue;
        const auto ms=row.at("from").get<double>()*1000;
        if (ms<start || ms>=end) continue;
        const auto bytes=row.dump().size()+1;
        if (bytes>budget) break;
        budget-=bytes;
        rows.push_back(row);
      }
    }
    return out;
  }

  void Run(const std::wstring& path,const std::string& root) {
    Check(CoInitializeEx(nullptr,COINIT_MULTITHREADED));
    struct Apartment { ~Apartment(){ CoUninitialize(); } } apartment;
    Framework framework;
    PrepTrack picture(path,true);
    picture_=&picture;
    bool split=HasAudio(path);
    PrepTrack audio(split ? AudioPath(path) : path,false,!split);
    const auto dir=Mailbox(root);
    const auto background=Background(path);
    local::RigSearch search;
    const auto plan=Json{{"mode","videoPlan"},{"durationMs",picture.duration}}.dump();
    std::vector<uint8_t> buffer(32768);
    const auto length=phub_video_chunk(reinterpret_cast<const uint8_t*>(plan.data()),plan.size(),
        this,Invoke,buffer.data(),buffer.size());
    Require(length>0 && static_cast<size_t>(length)<=buffer.size() && !cancelled_);
    const auto spans=Json::parse(buffer.begin(),buffer.begin()+length).at("spans");
    Require(spans.is_array() && !spans.empty());
    const auto count=static_cast<int>(spans.size());
    Json notes{{"narration",Json::array()},{"dialogue",Json::array()},{"duration",picture.duration},
               {"fingerprint",Fingerprint(path)}};
    std::string previous;
    int64_t tokens=0;
    bool metered=true;
    auto began=GetTickCount64();
    for (int i=0;i<count;++i) {
      start_=spans.at(i).at(0).get<int>();
      end_=spans.at(i).at(1).get<int>();
      auto part=std::to_string(i+1)+"/"+std::to_string(count);
      Stage("识别对白 "+part);
      auto pcm=audio.Pcm(start_,end_,cancelled_);
      Require(!cancelled_);
      dialogue_=Json::array();
      const auto tmp=dir/L"input.tmp", transcript=dir/L"result.json";
      {
        std::ofstream out(tmp,std::ios::binary);
        out.write(reinterpret_cast<const char*>(pcm.data()),static_cast<std::streamsize>(pcm.size()*2));
        out.close();
        Require(bool(out));
      }
      {
        std::lock_guard<std::mutex> lock(mutex_);
        Require(!cancelled_,"cancelled");
        std::filesystem::rename(tmp,dir/L"input.pcm");
      }
      const auto deadline=GetTickCount64()+240000;
      while (!std::filesystem::exists(transcript)) {
        Require(!cancelled_ && GetTickCount64()<deadline && std::filesystem::is_directory(dir));
        Sleep(100);
      }
      {
        Require(std::filesystem::file_size(transcript)<=1024*1024);
        std::ifstream in(transcript,std::ios::binary);
        in>>dialogue_;
        Require(dialogue_.is_array());
      }
      Require(std::filesystem::remove(transcript));
      Stage("分析画面并生成解说 "+part);
      images_.clear();
      std::string web;
      Endpoint();
      if (background.contains("video") && background.at("video").contains("title") &&
          background.at("video").at("title").is_string())
        web=search.Lookup(owner_,"video",background.at("video").at("title").get<std::string>(),cancelled_);
      Require(!cancelled_);
      auto input=Json{{"webContext",web},{"mode","videoPreparation"},{"duration",end_-start_},{"dialogue",dialogue_},
                      {"meta",Window(background,start_,end_)},{"offsetMs",start_},{"shots",Shots()},{"previous",previous}}.dump();
      std::vector<uint8_t> result(512*1024);
      auto n=phub_video_chunk(reinterpret_cast<const uint8_t*>(input.data()),input.size(),this,Invoke,
                              result.data(),result.size());
      Require(n>0 && static_cast<size_t>(n)<=result.size() && !cancelled_);
      auto page=Json::parse(result.begin(),result.begin()+n);
      ValidateNotes(page);
      previous=page.at("summary").get<std::string>();
      if (!previous.empty()) notes["summaries"].push_back(Json::array({start_,end_,previous}));
      for (auto name:{"narration","dialogue"}) {
        for (const auto& row:page.at(name)) {
          Require(row[1]<=end_-start_);
          notes[name].push_back(Json::array({row[0].get<int>()+start_,row[1].get<int>()+start_,row[2]}));
        }
      }
      Require(page.at("usage").is_array() && page.at("usage").size()==2);
      for (const auto& usage:page.at("usage")) {
        auto& value=usage.at("tokens");
        if (!value.is_number_unsigned() || value>INT_MAX) metered=false;
        else tokens+=value.get<int64_t>();
      }
    }
    if (background.contains("video") && background.at("video").contains("title")) {
      const auto& title=background.at("video").at("title");
      if (title.is_string()) notes["title"]=title;
    }
    notes["seconds"]=(GetTickCount64()-began)/1000;
    if (metered) notes["tokens"]=tokens;
    ValidateNotes(notes);
    auto data=notes.dump();
    std::lock_guard<std::mutex> lock(mutex_);
    Endpoint();
    // An interrupted extension that used the previous notes needs fresh
    // consent to run against their replacement. Keep independent sampling.
    if (invalidatePlan_)
      Require(DeleteFileW((path+L".analysis-partial").c_str()) || GetLastError()==ERROR_FILE_NOT_FOUND);
    local::VideoNotes(owner_,key,&data);
    stage_.clear();
    active=false;
  }
 public:
  static std::filesystem::path Mailbox(const std::string& root) {
    Require(!root.empty() && root.find('\0')==root.npos);
    const auto dir=std::filesystem::u8path(root);
    Require(dir.is_absolute() && dir.filename().wstring().find(L"phub-asr-")==0 &&
            std::filesystem::is_directory(dir) &&
            std::filesystem::equivalent(dir.parent_path(),std::filesystem::temp_directory_path()) &&
            !(GetFileAttributesW(dir.c_str())&FILE_ATTRIBUTE_REPARSE_POINT) && std::filesystem::is_empty(dir));
    return dir;
  }
  const std::string key;
  std::atomic<bool> active{true};
  Preparation(std::string owner,std::string revision,std::string id,bool invalidatePlan)
      :owner_(std::move(owner)),revision_(std::move(revision)),invalidatePlan_(invalidatePlan),key(std::move(id)) {}
  static void Start(const std::shared_ptr<Preparation>& job,const std::wstring& path,const std::string& root) {
    std::thread([job,path,root] {
      try { job->Run(path,root); }
      catch (...) {
        std::lock_guard<std::mutex> lock(job->mutex_);
        job->stage_=job->cancelled_ ? "备课已停止" : "视频备课失败";
        job->active=false;
      }
    }).detach();
  }
  void Cancel() {
    std::lock_guard<std::mutex> lock(mutex_);
    cancelled_=true;

  }
  std::string Status(bool running) {
    std::lock_guard<std::mutex> lock(mutex_);
    if (running && stage_.empty()) return "正在保存";
    return running && cancelled_ ? "正在停止" : stage_;
  }
};
}  // namespace phub::video
