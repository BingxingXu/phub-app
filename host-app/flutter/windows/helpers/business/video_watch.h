#pragma once
#include "video_preparation.h"
#include "video_profile.h"
#include "../../../../plugins/phub_media/windows/watch_agent.h"

namespace phub::video {
// The player supplies only recent evidence. A worker owns each Rig turn,
// so closing the window never waits for HTTP and no worker touches an HWND.
class VideoWatch {
  struct Turn final : WatchAgentTurn {
    std::string owner,revision;
    std::shared_ptr<const WatchProfile> profile;
    bool Current() const override {
      return !cancelled && (!local::LoginConfigured() || local::RestoreAccount().owner==owner) &&
          local::CustomModel::Load(owner).revision==revision &&
          profile->Matches(local::LoadGuest(owner).Get(profile->id));
    }
    std::string Model(const Json& body) override {
      auto config=local::CustomModel::Load(owner);
      Require(!cancelled && !revision.empty() && config.revision==revision);
      return config.Video(body.dump(),cancelled);
    }
  };
  std::string owner_,revision_;
  std::shared_ptr<const WatchProfile> profile_;
  std::string title_;
  WatchClock clock_;
 public:
  VideoWatch(std::string owner,std::string revision,const local::Role& role,Json notes)
      :owner_(std::move(owner)),revision_(std::move(revision)),profile_(std::make_shared<WatchProfile>(role)),
       title_(notes.value("title",std::string{})),
       clock_(std::move(notes)) {
    title_=TrackPages::DisplayText(title_) ? Limited(title_,160) : std::string{};
  }
  void Cancel(bool seek=false) { clock_.Cancel(seek); }
  std::string Tick(int64_t ms,int64_t duration) {
    return clock_.Tick(ms,[this](int64_t at,Json input) {
      input["persona"]="你是"+profile_->name+"。\n"+profile_->persona;
      input.at("state")["title"]=title_;
      auto turn=std::make_shared<Turn>();
      turn->owner=owner_;
      turn->revision=revision_;
      turn->at=at;
      turn->profile=profile_;
      std::thread([turn,input=std::move(input)]() mutable {
        turn->Run(input,phub_video_chunk);
      }).detach();
      return turn;
    },duration);
  }
};
}  // namespace phub::video
