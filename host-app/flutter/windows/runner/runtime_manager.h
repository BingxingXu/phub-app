#pragma once

#include <cstdint>
#include <memory>
#include <functional>
#include <string>
#include <vector>

namespace phub {
namespace video { struct Record; struct PlaybackRequest; struct PlaybackReply; }

struct Entry {
  std::string id, title, description, runtime, reason;
  bool mediaConsent = false;
};

struct Snapshot {
  std::string entry, session, state, error;
  int64_t generation = 0;
  int64_t seq = 0;
};

// Owned by the native application's message loop, never by a Dart isolate.
class RuntimeManager {
 public:
  RuntimeManager();
  ~RuntimeManager();
  RuntimeManager(const RuntimeManager&) = delete;
  RuntimeManager& operator=(const RuntimeManager&) = delete;

  std::function<bool(const std::string&, const std::string&, std::string&)> prepareCopy;
  std::function<std::string(const std::string&, const std::string&, const std::string&)> onVisit;
  std::function<void(const std::string&, const std::string&, const std::string&)> onProgress;
  std::function<bool(const std::string&, const std::string&)> resumeGame;
  using RigReply = std::function<void(std::string)>;
  std::function<void(std::string,std::string,std::string,bool,RigReply)> onRig;
  std::function<void(const std::string&)> onRigClose;
  std::function<void(const std::string&)> onStudio;
  std::function<void(unsigned)> onPet;
  void ChangeOwner(const std::string& owner);
  std::vector<Entry> Catalog() const;
  std::vector<Snapshot> Sessions() const;
  const Snapshot* Open(const std::string& entry, const std::string& selection = std::string(), bool mediaApproved = false);
  bool Control(const std::string& session, int64_t generation, bool close);
  std::vector<video::Record*> VideoStatus() const;
  video::PlaybackReply VideoControl(const std::string& owner,video::PlaybackRequest request);
  bool Poll();
  bool Active() const;
  bool DemoAvailable() const;
  bool OpenLocal(const std::vector<uint8_t>& bytes,const std::string& id);
  bool OpenDemo(const std::vector<uint8_t>& binding);
  void CloseDemo();

 private:
  struct Task;
  std::vector<std::unique_ptr<Task>> tasks_;
  std::unique_ptr<Task> demo_;
  std::vector<std::unique_ptr<Task>> imports_;
  std::string owner_;
  int64_t activeMedia_=0;
  uint64_t mediaEpoch_=0;
  void ActivateMedia(const Task& task);
  int64_t generation_ = 0;
  int64_t sequence_ = 0;  // Recents compares events across different tasks.
};

}  // namespace phub
