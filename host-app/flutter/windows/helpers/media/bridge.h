#pragma once
#include "http.h"
#include <atomic>
#include <chrono>
#include <memory>
#include <mutex>

namespace phub::media {
// Populated only by the native window owner after verifying the bundle. The
// immutable authorization epoch must change on revocation, login and logout.
struct Approved {
  bool validated = false;  // Windows device acceptance gate, closed by default
  std::string account, app, epoch;
  bool preview = false;
  Origins network, media, cookie_media;
  // Opt-in anonymous reads and CDN subdomains for a verified package only.
  // Exact HTTPS origins approved by the user for this window. Never inferred from cookie groups.
  Origins text_api;
  Origins anonymous, media_suffixes, resources, reads, binary, exchanges;
  std::string resource_array;
  std::map<std::string,std::string> images, projections;
  std::map<std::string, Origins> groups;
  std::set<std::string> remembered;
  Site registrable;
  std::function<bool()> current;
};
void Restrict(Approved& grant, const std::string& verified_manifest);
struct Range {
  std::string bytes;
  uint64_t total;
};
using Fetch = std::function<Range(uint64_t, uint32_t)>;
struct PreparedTracks {
  Fetch audio;
  bool ended=false;
};

struct Tracks { Fetch video, audio; Guard current; };

class Bridge : public std::enable_shared_from_this<Bridge> {
 public:
  explicit Bridge(Approved grant);
  // Invoke from a worker. Return a MiniAppHost callback JSON envelope.
  std::string Invoke(const std::string& method, const std::vector<std::string>& args) noexcept;
  // Called from the native video element, never via the Flutter channel.
  std::string ReadImage(const std::string& src);
  void CheckHLS(const std::string& root) const;
  std::string ReadHLS(const std::string& root,const std::string& address,size_t limit,int64_t offset=-1) const;
  Tracks OpenSingle(const std::string& src);
  Tracks OpenTracks(const std::string& src, const std::string& sources, const std::string& tracks);
  Fetch OpenMp4(const std::string& src, const std::string& media_sources, Guard* current=nullptr);
  void Close();
  void Revoke();
  ~Bridge();
 private:
  struct Session;
  void Active() const;
  std::string Create(const std::string& url, const std::string& options);
  void Clear(const std::string& handle);
  std::shared_ptr<Session> Find(const std::string& id);
  Response RequestGroup(Request req, const std::string& handle, bool status, const std::string& options, const Guard& pending);
  struct Resource {
    std::weak_ptr<Session> owner;
    Url target;
    std::chrono::steady_clock::time_point expires;
  };
  std::map<std::string,Resource> resources_;
  const Approved grant_;
  std::atomic<bool> closed_{false};
  std::mutex lock_;
  std::map<std::string, std::shared_ptr<Session>> sessions_;
  std::map<std::string, std::shared_ptr<std::atomic<bool>>> cancelled_;
};
}  // namespace phub::media
