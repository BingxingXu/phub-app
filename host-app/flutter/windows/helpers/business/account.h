#pragma once

#include "roles.h"

namespace phub::local {
// A native session never crosses Flutter's codec. Owner is a path-safe, per-site key.
struct Account {
  std::string owner, name, access, refresh;
  long long expires = 0;
  std::string id, email;
  std::string login;
  bool SameLogin(const Account& other) const { return owner == other.owner && login == other.login; }
  bool SignedIn() const { return !owner.empty(); }
  bool Expired() const;
};

// Only opaque release keys and public metadata cross Flutter. The runtime
// accepts a replacement only for a matching embedded policy and signing key.
struct MarketOffer {
  std::string key, title, description, release, build, manifest, target, revision, icon;
  bool installed = false;
  std::string approval{}, digest{};
  int bytes = 0;
  std::string cover{};
  std::string packageUrl{};
};
struct OwnerRequest {
  bool opening = false;
  std::string scope, query, target;
  MarketOffer selected;
  std::vector<MarketOffer> rows;
  void Run(Account& account, const std::atomic<bool>& cancelled);
};
struct MarketCopy {
  std::string target, key, revision;
  int size = 0;
  bool valid = false;
  std::string digest{};
};
std::vector<MarketOffer> BrowseMarket(const std::string& owner,
                                     const std::set<std::string>& supported, const std::atomic<bool>& cancelled);
std::string ObtainMarket(const MarketOffer& offer, const std::atomic<bool>& cancelled);
std::vector<MarketCopy> MarketCopies(const std::string& owner);
bool PrepareMarketLaunch(const std::string& owner,const std::string& target,std::string& update) noexcept;
bool VerifyMarketCopy(const std::string& owner, const std::string& target) noexcept;

struct SearchConfig {
  std::string address, revision;
  bool enabled = false;
  static SearchConfig Load(const std::string& owner);
  std::string Endpoint() const;
  bool Save(const std::string& owner, const std::string& url, bool on);
};

// Owned by a single game session or video job. Chat queries are never cached.
class RigSearch {
  std::string previous_, context_;
 public:
  std::string Lookup(const std::string& owner, const std::string& kind, const std::string& text,
                     const std::atomic<bool>& cancelled) noexcept;
};

std::vector<uint8_t> RigDownload(const std::string& url,const std::atomic<bool>& cancelled);
std::vector<uint8_t> RigPost(Account account,const std::string& op,const std::string& mime,
                             std::vector<uint8_t> body,const std::atomic<bool>& cancelled,
                             const std::function<void(std::string)>& emit);

struct CustomModel {
  std::string address, model, key, revision;
  static CustomModel Load(const std::string& owner);
  void Save(const std::string& owner, std::string url, std::string name, std::string secret);
  std::string Video(const std::string& body,const std::atomic<bool>& cancelled) const;
  std::string Send(const std::string& system,const std::string& input,
                   const std::atomic<bool>& cancelled) const;
};

CustomModel CloudAccess(Account& account, const std::string& model, const std::string& role,
                        const std::atomic<bool>& cancelled, bool refresh);
std::string CloudChat(Account& account,const std::string& model,const std::string& role,
                      const std::string& system,const std::string& input,const std::atomic<bool>& cancelled);
std::string VoiceKey(const std::string& id);
bool CatalogConfigured();
std::string ProxyAddress(std::string value);
#ifdef PHUB_SCAN
std::string ResolveScan(const std::string& qr, Account& account);
#endif
std::vector<uint8_t> Portrait(const std::string& id, const std::string& hash,
                              const std::string& owner, bool offline);
std::vector<uint8_t> RoleModelPackage(Account& account, const Card& card);
std::vector<uint8_t> RoleMedia(Account& account, const Card& card, bool install, bool offline);
struct Directory {
  std::vector<Card> cards;
  std::string cursor;
  bool partial = false;
  void Fetch(Account& account, const std::string& action, const std::string& id, bool enabled);
};

struct ServiceTransfer {
  std::string action, key, content, grant, stamp, origin;
  std::vector<uint8_t> bytes;
  void Run(Account& account);
};
void ServiceArchive(const std::string& owner, const std::function<bool(std::string&)>& update);

struct AccountPage {
  struct AppGrant { std::string id, name; std::vector<std::string> scopes; };
  std::vector<AppGrant> grants;
  std::string app_id, permission;
  std::vector<std::pair<std::string, std::string>> models;
  std::string page, action, name, bio, version, code, balance, avatar;
  bool tested = false;
  bool remove = false, has_photo = false, redeemed = false;
  void Run(Account& account);
};

void RequestMail(const std::string& action, const std::string& email, const std::string& password);
bool LoginConfigured();
Account RestoreAccount();
Account Authenticate(const std::string& email, const std::string& password);
Account RefreshAccount(const Account& account, bool rejected = false);
void SaveAccount(const Account& next, const Account& expected);
void Revoke(const Account& account) noexcept;
}  // namespace phub::local
