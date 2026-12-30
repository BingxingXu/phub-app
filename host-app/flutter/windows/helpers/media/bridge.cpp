#include "bridge.h"
#include "projection.h"
#include <algorithm>
#include <charconv>
#include <ctime>
#include <nlohmann/json.hpp>
#if NLOHMANN_JSON_VERSION_MAJOR < 3 || (NLOHMANN_JSON_VERSION_MAJOR == 3 && NLOHMANN_JSON_VERSION_MINOR < 11)
#error Windows media requires nlohmann/json 3.11 or later
#endif

namespace phub::media {
namespace {
using Json = nlohmann::json;
std::string BinaryBody(const std::string& bytes) {
  Require(bytes.size()<=256*1024,"invalid_response");
  static constexpr char alphabet[]="ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/";
  std::string out;
  out.reserve(4*((bytes.size()+2)/3));
  unsigned bits=0, count=0;
  for (unsigned char byte:bytes) {
    bits=(bits<<8)|byte;
    count+=8;
    while (count>=6) {
      count-=6;
      out+=alphabet[(bits>>count)&63];
    }
  }
  if (count) out+=alphabet[(bits<<(6-count))&63];
  while (out.size()%4) out+='=';
  return out;
}
void Keys(const Json& obj, const std::set<std::string>& allowed) {
  Require(obj.is_object());
  for (auto it = obj.begin(); it != obj.end(); ++it) Require(allowed.count(it.key()) == 1);
}
Json RequestOptions(const std::string& raw) {
  // Reject repeated keys before the JSON object silently keeps the last one.
  // Headers are the only object-valued request option.
  std::set<std::string> options,headers;
  return Json::parse(raw,[&](int depth,Json::parse_event_t event,const Json& key) {
    if (event==Json::parse_event_t::key) {
      const auto& name=key.get_ref<const std::string&>();
      if (depth==1) Require(options.insert(name).second);
      if (depth==2) Require(headers.size()<24 && headers.insert(name).second);
    }
    return true;
  });
}
void CheckReferer(const std::string& value,const Origins& network) {
  Require(value.find('?')==value.npos && network.count(Parse(value).Origin()),"host_not_allowed");
}
Headers RequestHeaders(const Json& headers, const Origins& network) {
  static const std::set<std::string> allowed{
    "accept","accept-language","user-agent","x-requested-with","referer","content-type",
    "x-khronos","x-helios","x-medusa","x-ss-stub","x-ss-req-ticket","x-gorgon",
    "x-argus","x-ladon","x-xs-from-web","x-ss-dp","x-tt-request-tag","x-tt-store-region",
    "x-tt-store-region-src","x-vc-bdturing-sdk-version","lc","sdk-version","x-reading-request",
    "content-encoding"
  };
  Require(headers.is_object() && headers.size()<=24);
  Headers out;
  size_t bytes=0;
  for (auto it=headers.begin();it!=headers.end();++it) {
    auto name=it.key();
    for (auto& c:name) if (c>='A' && c<='Z') c+='a'-'A';
    Require(allowed.count(name) && !out.count(name));
    const auto& value=it.value().get_ref<const std::string&>();
    Require(value.size()<=4096 && std::all_of(value.begin(),value.end(),
        [](unsigned char c){return c>=32 && c<=126;}));
    bytes+=name.size()+value.size();
    Require(bytes<=16384);
    if (name=="referer") CheckReferer(value,network);
    out.emplace(std::move(name),value);
  }
  return out;
}
Headers MediaHeaders(const Json& headers, const Origins& network) {
  Headers out;
  Require(headers.is_object());
  for (auto it=headers.begin(); it != headers.end(); ++it) {
    auto value = it.value().get<std::string>();
    Require(HeaderValue(value));
    if (it.key()=="Referer") CheckReferer(value,network);
    else Require(it.key()=="User-Agent");
    out[it.key()] = value;
  }
  return out;
}
std::string Status(const std::string& body) {
  auto raw = Json::parse(body);
  Require(raw.at("code").is_number_integer(), "invalid_response");
  Json safe{{"code",raw.at("code")}};
  if (raw.contains("data") && raw.at("data").is_object() && raw.at("data").contains("code")) {
    Require(raw.at("data").at("code").is_number_integer(), "invalid_response");
    safe["data"]["code"] = raw.at("data").at("code");
  }
  return safe.dump();
}
std::string StorageKey(const Approved& grant, const std::string& group, const Origins& origins) {
  // A new consent (including a changed host set) cannot restore an old jar.
  return Json::array({"group-v1", grant.account, grant.app, grant.preview, grant.epoch, group, origins}).dump();
}
Jar Restore(const std::string& raw) {
  Jar jar;
  if (raw.empty()) return jar;
  auto array = Json::parse(raw);
  Require(array.is_array() && array.size() <= 32, "storage_error");
  for (const auto& c : array) {
    auto expiry = c.at(5).get<int64_t>();
    if (expiry <= std::time(nullptr)) continue;
    Require(!c.at(3).get<std::string>().empty(), "storage_error");
    jar.push_back({c.at(0), c.at(1), c.at(2), c.at(3), c.at(4), expiry});
  }
  return jar;
}
std::string Serialize(const Jar& jar) {
  Json out = Json::array();
  for (const auto& c : jar) {
    if (c.expiry > std::time(nullptr)) out.push_back(Json::array({c.name,c.value,c.domain,c.path,c.host_only,c.expiry}));
  }
  return out.dump();
}
uint64_t Number(std::string_view text) {
  uint64_t n{};
  auto parsed = std::from_chars(text.data(), text.data()+text.size(), n);
  Require(parsed.ec == std::errc{} && parsed.ptr == text.data()+text.size(), "invalid_response");
  return n;
}
Range Chunk(Response response, uint64_t offset, uint32_t count,bool mp4=true) {
  auto& range = response.range;
  auto dash = range.find('-'), slash = range.find('/');
  Require(response.status==206 && range.rfind("bytes ",0)==0 && dash > 6 &&
          slash > dash && slash != range.npos && !response.body.empty(), "invalid_response");
  const std::string_view view(range);
  auto first = Number(view.substr(6,dash-6)), last = Number(view.substr(dash+1,slash-dash-1));
  auto total = Number(view.substr(slash+1));
  Require(first==offset && last>=first && last<total && total <= (uint64_t{1} << 40) &&
          last-first+1 == response.body.size() && response.body.size()<=count, "invalid_response");
  if (mp4 && !offset) {
    Require(response.body.size() >= 12 && response.body.compare(4,4,"ftyp")==0, "invalid_response");
  }
  return {std::move(response.body),total};
}
bool MediaHost(const Approved& grant, const Url& url) {
  if (grant.media.count(url.Origin())) return true;
  for (const auto& domain : grant.media_suffixes) {
    const std::string suffix = "." + domain;
    if (url.host.size() > suffix.size() &&
        url.host.compare(url.host.size()-suffix.size(),suffix.size(),suffix)==0) return true;
  }
  return false;
}
std::string MediaKey(const Url& url) {
  auto path=url.Path();
  for (auto& ch:path) if (ch>='A' && ch<='Z') ch=static_cast<char>(ch-'A'+'a');
  Require((path.size()<5 || path.compare(path.size()-5,5,".m3u8")!=0) &&
          (path.size()<4 || path.compare(path.size()-4,4,".mpd")!=0));
  return url.Origin()+url.target;
}
struct Source {
  Url url;
  Headers headers;
  std::string handle;
};
}  // namespace

void Restrict(Approved& grant, const std::string& manifest) {
  Require(manifest.size()<=1024*1024);
  auto doc = Json::parse(manifest);
  Require(doc.is_object());
  if (doc.contains("networkHosts")) {
    Origins network;
    const auto& hosts=doc.at("networkHosts");
    Require(hosts.is_array() && hosts.size()<=128);
    for (const auto& value:hosts) {
      auto host=value.get<std::string>();
      auto url=Parse("https://"+host);
      Require(url.host==host);
      if (grant.network.count(url.Origin())) network.insert(url.Origin());
    }
    grant.network=std::move(network);
  } else if (!grant.projections.empty()) throw Denied{"invalid_value"};
  auto groups=doc.value("networkGroups",Json::array());
  auto domains=doc.value("mediaDomains",Json::array());
  Require(groups.is_array() && groups.size()<=16 && domains.is_array() && domains.size()<=64);
  std::map<std::string,Origins> allowed;
  std::set<std::string> declared;
  for (const auto& group : groups) {
    Keys(group,{"id","origins"});
    auto id=group.at("id").get<std::string>();
    Require(declared.insert(id).second);
    if (!grant.groups.count(id)) continue;
    auto list=group.at("origins");
    Require(list.is_array() && !list.empty() && list.size()<=16);
    Origins origins;
    for (const auto& raw : list) {
      auto url=Parse(raw);
      Require(url.target=="/" && origins.insert(url.Origin()).second);
    }
    // Never silently expand or shrink a remembered grant.
    if (grant.groups.at(id)==origins) {
      CheckGroup(origins, grant.network, grant.registrable);
      allowed.emplace(id,origins);
    }
  }
  grant.groups=std::move(allowed);
  Origins suffixes, anonymous;
  decltype(grant.images) images;
  for (const auto& value : doc.value("networkHosts",Json::array())) {
    const auto origin=Parse("https://" + value.get<std::string>()).Origin();
    if (grant.images.count(origin)) images.emplace(origin,grant.images.at(origin));
    if (grant.network.count(origin) && grant.anonymous.count(origin)) anonymous.insert(origin);
  }
  for (auto it=grant.text_api.begin();it!=grant.text_api.end();) {
    if (anonymous.count(*it)) ++it;
    else it=grant.text_api.erase(it);
  }
  grant.images=std::move(images);
  grant.anonymous=std::move(anonymous);
  for (const auto& domain : grant.media_suffixes) {
    Require(grant.registrable && grant.registrable(domain)==domain &&
            Parse("https://"+domain).host==domain && domain.find('.')!=domain.npos);
    if (std::find(domains.begin(),domains.end(),"*."+domain)!=domains.end()) suffixes.insert(domain);
  }
  grant.media_suffixes=std::move(suffixes);
  Origins media;
  for (const auto& origin : grant.media) {
    auto host=Parse(origin).host;
    for (const auto& raw : domains) {
      auto name=raw.get<std::string>();
      auto wildcard=name.rfind("*.",0)==0;
      auto domain=wildcard ? name.substr(2) : name;
      Require(Parse("https://"+domain).host==domain && grant.registrable && !grant.registrable(domain).empty());
      if ((!wildcard && host==domain) ||
          (wildcard && host.size()>domain.size()+1 &&
           host.compare(host.size()-domain.size()-1,domain.size()+1,"."+domain)==0)) {
        media.insert(origin);
      }
    }
  }
  grant.media=std::move(media);
}
struct Bridge::Session {
  std::string group, site, key, incarnation;
  Origins origins;
  Jar cookies;
  std::atomic<bool> live{true};
  bool persistent = false;
  void Open() {
    if (!persistent) return;
    WithSecretLock(key,[&] {
      auto raw=ReadSecret(key);
      if (!raw.empty()) {
        auto root=Json::parse(raw);
        incarnation=root.at("id");
        cookies=Restore(root.at("cookies"));
      } else {
        incarnation=NewHandle();
        WriteSecret(key,Json{{"id",incarnation},{"cookies","[]"}}.dump());
      }
    });
  }
  void Lock(const Guard& work, bool save = false) const {
    if (!persistent) return work();
    WithSecretLock(key,[&] {
      auto raw=ReadSecret(key);
      Require(!raw.empty() && Json::parse(raw).at("id")==incarnation,"closed");
      work();
      if (save) WriteSecret(key,Json{{"id",incarnation},{"cookies",Serialize(cookies)}}.dump());
    });
  }
  // Called with the window's state lock and the DPAPI key lock held.
  // A second window may have rotated or removed persistent cookies.
  void Refresh() {
    if (!persistent) return;
    auto current=Restore(Json::parse(ReadSecret(key)).at("cookies"));
    for (const auto& c : cookies) {
      if (c.expiry || current.size()>=32) continue;
      auto same=[&](const auto& other) {
        return c.name==other.name && c.path==other.path && c.domain==other.domain;
      };
      if (std::none_of(current.begin(),current.end(),same)) current.push_back(c);
    }
    cookies=std::move(current);
  }
  std::string GetHeader(const Url& url) {
    std::string value;
    Lock([&]{
      Check(url);
      Refresh();
      value=Header(cookies,url,std::time(nullptr));
    });
    return value;
  }
  void Check(const Url& url) const {
    Require(live, "closed");
    Require(origins.count(url.Origin()), "host_not_allowed");
  }
};
Bridge::Bridge(Approved grant) : grant_(std::move(grant)) {}
Bridge::~Bridge() { Close(); }
void Bridge::Active() const {
  Require(grant_.validated && grant_.current && !grant_.epoch.empty() &&
          !grant_.account.empty() && !grant_.app.empty(), "unavailable");
  Require(!closed_ && grant_.current(), "closed");
}
void Bridge::Close() {
  closed_ = true;
  std::lock_guard<std::mutex> lock(lock_);
  for (auto& entry : sessions_) entry.second->live = false;
  sessions_.clear();
  resources_.clear();
  for (auto& entry : cancelled_) *entry.second=true;
  cancelled_.clear();
}
void Bridge::Revoke() {
  Close();
  for (const auto& group : grant_.groups) {
    if (grant_.remembered.count(group.first))
      WithSecretLock(StorageKey(grant_,group.first,group.second),[&] {
        EraseSecret(StorageKey(grant_,group.first,group.second));
      });
  }
}
std::string Bridge::Create(const std::string& url, const std::string& options) {
  auto args = Json::parse(options);
  Keys(args, {"group","persist"});
  auto s = std::make_shared<Session>();
  s->group = args.at("group").get<std::string>();
  Require(!s->group.empty() && s->group.size()<=64 &&
          s->group.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789_.-")==s->group.npos &&
          s->group.find_first_of("_.-")!=0);
  auto g = grant_.groups.find(s->group);
  Require(g!=grant_.groups.end(), "consent_required");
  s->site = CheckGroup(g->second,grant_.network,grant_.registrable);
  s->origins = g->second;
  s->Check(Parse(url));
  s->persistent = args.value("persist", false);
  Require(!s->persistent || grant_.remembered.count(s->group), "consent_required");
  s->key = StorageKey(grant_,s->group,s->origins);
  std::lock_guard<std::mutex> lock(lock_);
  Active();
  for (auto it=sessions_.begin(); it!=sessions_.end(); ++it) {
    auto existing=it->second;
    if (s->key!=existing->key || s->persistent!=existing->persistent) continue;
    try {
      existing->Lock([]{});
      return it->first;
    } catch (const Denied& error) {
      if (std::string(error.code)!="closed") throw;
      existing->live=false;
      sessions_.erase(it);
      break;
    }
  }
  Require(sessions_.size() < 32, "busy");
  s->Open();
  auto handle = NewHandle();
  Active();
  sessions_.emplace(handle,s);
  return handle;
}
void Bridge::Clear(const std::string& id) {
  std::lock_guard<std::mutex> lock(lock_);
  Active();
  auto it = sessions_.find(id);
  Require(it!=sessions_.end(),"closed");
  auto session = it->second;
  session->live = false;
  sessions_.erase(it);
  for (auto r=resources_.begin();r!=resources_.end();)
    if (r->second.owner.lock()==session) r=resources_.erase(r);
    else ++r;
  if (session->persistent) session->Lock([&]{ EraseSecret(session->key); });
}
std::shared_ptr<Bridge::Session> Bridge::Find(const std::string& id) {
  std::lock_guard<std::mutex> lock(lock_);
  Active();
  auto it=sessions_.find(id);
  Require(it!=sessions_.end(),"closed");
  return it->second;
}
Response Bridge::RequestGroup(Request req, const std::string& handle, bool status, const std::string& options, const Guard& pending) {
  auto session = Find(handle);
  for (int hop=0; hop<=4; ++hop) {
    const auto route=req.url.Origin()+req.url.Path();
    if (!grant_.projections.empty() || !grant_.exchanges.empty())
      Require(req.method=="GET" && (status ? grant_.exchanges.count(route) : grant_.projections.count(route)),
              "host_not_allowed");
    Jar credentials;
    auto check=[&]{ Active(); pending(); session->Lock([&]{ session->Check(req.url); }); };
    {
      std::lock_guard<std::mutex> lock(lock_);
      check();
      req.headers.erase("Cookie");
      auto cookie = session->GetHeader(req.url);
      credentials=session->cookies;
      if (!cookie.empty()) req.headers["Cookie"]=cookie;
    }
    auto reply=Send(req,check);
    if (reply.status>=300 && reply.status<400) {
      Require(req.method=="GET","host_not_allowed");
      auto next=Redirect(req.url,reply.location);
      // Caller headers belong to the original origin. Rebuild only the
      // target's own session cookies after the next permission check.
      if (next.Origin()!=req.url.Origin()) req.headers.clear();
      req.url=std::move(next);
      continue;
    }
    Require(reply.cookies.empty() || status, "invalid_response");
    std::lock_guard<std::mutex> lock(lock_);
    check();
    if (status) reply.body=Status(reply.body);
    else {
      Require(grant_.projections.count(route),"unavailable");
      auto bind=[&](const Url& url)->Json {
        if (!grant_.resources.count(url.Origin()) || !grant_.anonymous.count(url.Origin())) return nullptr;
        const auto now=std::chrono::steady_clock::now();
        if (resources_.size()>=256) {
          auto oldest=std::min_element(resources_.begin(),resources_.end(),[](const auto& a,const auto& b) {
            return a.second.expires<b.second.expires;
          });
          resources_.erase(oldest);
        }
        const auto ref=NewHandle().substr(3,36);
        Require(ref.size()==36 && ref.find_first_not_of("0123456789abcdef")==ref.npos &&
            resources_.emplace(ref,Resource{session,url,now+std::chrono::seconds(60)}).second);
        return Json{{"origin",url.Origin()+"/"},{"ref",ref}};
      };
      reply.body=projection::Project(Json::parse(grant_.projections.at(route)),Json::parse(options),
                                     reply.body,credentials,bind);
    }
    if (!reply.cookies.empty()) {
      session->Lock([&]{
        Active();
        pending();
        session->Check(req.url);
        session->Refresh();
        for (const auto& line: reply.cookies)
          Accept(session->cookies,session->site,req.url,line,std::time(nullptr));
      },true);
    }
    reply.cookies.clear();
    return reply;
  }
  throw Denied{"host_not_allowed"};
}
std::string Bridge::Invoke(const std::string& method, const std::vector<std::string>& args) noexcept {
  const char* error="invalid_value";
  try {
    Json result{{"ok",true}};
    if (method=="getNetworkSupport" || method=="getVideoSupport") {
      result["capabilities"]=Json::object();
      if (grant_.validated && grant_.current && !closed_ && grant_.current()) {
        Active();
        if (method=="getNetworkSupport" && grant_.registrable) {
          if (!grant_.groups.empty()) result["capabilities"]["networkGroups"]=1;
          if (!grant_.remembered.empty()) result["capabilities"]["securePersistence"]=1;
        } else if (method=="getVideoSupport") {
          result["controlsVersion"]=1;
          result["qualityVersion"]=1;
          result["capabilities"]={{"mediaHeaders",1},{"backupSources",1},{"splitTracks",1}};
#if defined(PHUB_MEDIA_CLEARKEY) && PHUB_MEDIA_CLEARKEY
          result["capabilities"]["clearKey"]=1;
          result["capabilities"]["clearKeyQuality"]=1;
#endif
        }
      } else if (method=="getVideoSupport") throw Denied{"unavailable"};
      return result.dump();
    }
    Active();
    Require(args.size()<=2 && !args.empty() && args[0].size()<=8192);
    if (args.size()==2) Require(args[1].size() <= 1024*1024);
    if (method=="authorizeService") {
      auto origin=Parse(args.at(0)).Origin();
      Require(args.size()==1 && grant_.text_api.count(origin),"host_not_allowed");
      result["origin"]=origin;
    }
    else if (method=="createNetworkSession") result["sessionId"]=Create(args[0],args.at(1));
    else if (method=="clearNetworkSession") Clear(args[0]);
    else if (method=="cancelRequest") {
      std::lock_guard<std::mutex> lock(lock_);
      auto it=cancelled_.find(args[0]);
      if (it!=cancelled_.end()) *it->second=true;
    }
    else if (method=="requestWithOptions" || method=="request") {
      Require(args.size()==(method=="request" ? 1u : 2u));
      auto options = method=="request" ? Json::object() : RequestOptions(args.at(1));
      Keys(options,{"sessionId","method","headers","responseType","body","timeout","requestId","responseFields","resourceField","resourceRef"});
      Request req{Parse(args[0]), options.value("method","GET"), options.value("body",""),
                  RequestHeaders(options.value("headers",Json::object()),grant_.network)};
      Require((req.method=="GET" && req.body.empty()) || req.method=="POST");
      const auto type=options.value("responseType","text");
      const bool binary=type=="base64";
      if (options.contains("responseFields") || options.contains("resourceField"))
        Require(type=="text" && options.contains("sessionId") && req.method=="GET");
      std::shared_ptr<Session> owner;
      if (options.contains("resourceRef")) {
        Require(!options.contains("sessionId") && req.method=="GET" && type=="text");
        std::lock_guard<std::mutex> lock(lock_);
        auto node=resources_.extract(options.at("resourceRef").get<std::string>());
        Require(!node.empty(),"closed");
        const auto& resource=node.mapped();
        owner=resource.owner.lock();
        Require(owner && owner->live && std::chrono::steady_clock::now()<resource.expires &&
                args[0]==resource.target.Origin()+"/","closed");
        req.url=resource.target;
      }
      if (binary) {
        Require(!options.contains("sessionId") && grant_.binary.count(req.url.Origin()+req.url.Path()),"host_not_allowed");
        req.max_bytes=256*1024;
      } else Require(type=="text" || type=="status","unavailable");
      const auto id=options.value("requestId",std::string{});
      Require(!options.contains("requestId") || (!id.empty() && id.size()<=100));
      auto cancelled=std::make_shared<std::atomic<bool>>(false);
      if (!id.empty()) {
        std::lock_guard<std::mutex> lock(lock_);
        Require(cancelled_.size()<32 && cancelled_.emplace(id,cancelled).second,"busy");
      }
      auto pending=[&]{ Require(!*cancelled,"cancelled"); Require(!owner || owner->live,"closed"); };
      auto finish=[&]{
        if (!id.empty()) {
          std::lock_guard<std::mutex> lock(lock_);
          cancelled_.erase(id);
        }
      };
      // Resource references and projected group responses keep their narrower contracts.
      const bool textApi=type=="text" && !options.contains("sessionId") && !owner &&
                         grant_.text_api.count(req.url.Origin());
      Response reply;
      try {
        if (options.contains("sessionId")) {
          reply=RequestGroup(std::move(req), options.at("sessionId"),type=="status",args.at(1),pending);
        } else if (textApi) {
          // WinHTTP disables ambient credentials, cookies and automatic redirects.
          // Never replay caller headers or a POST body to a second destination.
          reply=Send(req,[&]{ Active(); pending(); });
          Require(reply.status<300 || reply.status>=400,"host_not_allowed");
          reply.cookies.clear();
        } else {
          Require((type=="text" || binary) && req.method=="GET" && grant_.anonymous.count(req.url.Origin()) &&
                  (grant_.reads.count(req.url.Origin()+req.url.Path()) || grant_.resources.count(req.url.Origin())),"host_not_allowed");
          reply=Send(req,[&]{ Active(); pending(); });
          Require(reply.status==200,"invalid_response");
          reply.cookies.clear();
          if (binary) reply.body=BinaryBody(reply.body);
          else {
            auto json=Json::parse(reply.body);
            if (grant_.resources.count(req.url.Origin())) {
              const auto& key=grant_.resource_array;
              Require(!key.empty() && json.at(key).is_array(),"invalid_response");
              json=Json{{key,json.at(key)}};
            }
            reply.body=json.dump();
          }
        }
      }
      catch (...) { finish(); throw; }
      finish();
      pending();
      result["status"]=reply.status;
      result["body"]=reply.body;
      if (binary) result["encoding"]="base64";
      result["contentType"]=binary ? "application/octet-stream" : textApi ? reply.contentType : "application/json";
    } else throw Denied{"unavailable"};
    Active();
    return result.dump();
  } catch (const Denied& d) { error=d.code; }
  catch (...) {} // Never propagate a URL, cookie, response or parser error.
  return Json{{"ok",false},{"error",{{"code",error},{"message",""}}}}.dump();
}
std::string Bridge::ReadImage(const std::string& src) {
  Active();
  Require(src.size()<=4096);
  auto url=Parse(src);
  Require(grant_.images.count(url.Origin()) && url.target.rfind(grant_.images.at(url.Origin()),0)==0 &&
          (grant_.text_api.count(url.Origin()) ||
           url.target.find_first_not_of("ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789@/_.-")==url.target.npos),
          "host_not_allowed");
  Request request{url,"GET","",{},1024*1024};
  auto response=Send(request,[&]{ Active(); });
  Active();
  Require(response.status==200 && !response.body.empty() && response.body.size()<=request.max_bytes,"invalid_response");
  return std::move(response.body);
}
void Bridge::CheckHLS(const std::string& root) const {
  Active();
  Require(MediaHost(grant_,Parse(root)),"host_not_allowed");
}
std::string Bridge::ReadHLS(const std::string& root,const std::string& address,size_t limit,int64_t offset) const {
  Require(limit && limit<=(24u<<20) && offset>=-1 && offset<=(int64_t{1}<<40)-int64_t(limit));
  const auto url=Parse(address);
  auto check=[&] {
    CheckHLS(root);
    Require(url.Origin()==Parse(root).Origin() && MediaHost(grant_,url),"host_not_allowed");
  };
  check();
  Request request{url,"GET","",{{"Accept-Encoding","identity"}},limit};
  if (offset>=0) request.headers["Range"]="bytes="+std::to_string(offset)+"-"+std::to_string(offset+limit-1);
  auto response=Send(request,check);
  check();
  if (offset>=0) {
    Require(response.body.size()==limit,"invalid_response");
    return Chunk(std::move(response),uint64_t(offset),uint32_t(limit),false).bytes;
  }
  Require(response.status==200 && !response.body.empty() && response.body.size()<=limit,"invalid_response");
  return std::move(response.body);
}
Tracks Bridge::OpenSingle(const std::string& src) {
  return OpenTracks(src,Json::array({{{"src",src}}}).dump(),{});
}
Tracks Bridge::OpenTracks(const std::string& src, const std::string& sources, const std::string& tracks) {
  Require(sources.empty()!=tracks.empty());
  Tracks result;
  if (tracks.empty()) {
    result.video=OpenMp4(src,sources,&result.current);
    return result;
  }
  Require(tracks.size()<=65536);
  const auto pair=Json::parse(tracks,nullptr,false);
  Require(pair.is_object() && pair.size()==2 && pair.contains("videoSrc") && pair.contains("audioSrc"));
  const auto& video=pair.at("videoSrc");
  const auto& audio=pair.at("audioSrc");
  Require(video.is_object() && audio.is_object() && video.contains("src") && audio.contains("src") &&
          audio.at("src").is_string() && video.at("src")==src && audio.at("src")!=src);
  Require(MediaKey(Parse(src))!=MediaKey(Parse(audio.at("src").get<std::string>())));
  // Validate both legs before either cursor is exposed. Audio must never
  // enter the fallback list used by the picture decoder.
  Guard picture,sound;
  result.video=OpenMp4(src,Json::array({video}).dump(),&picture);
  result.audio=OpenMp4(audio.at("src").get<std::string>(),Json::array({audio}).dump(),&sound);
  result.current=[picture=std::move(picture),sound=std::move(sound)] { picture(); sound(); };
  return result;
}

Fetch Bridge::OpenMp4(const std::string& src, const std::string& media_sources, Guard* current) {
  Active();
  Require(media_sources.size() <= 65536);
  auto list = Json::parse(media_sources);
  Require(list.is_array() && !list.empty() && list.size()<=4 && list.at(0).at("src")==src);
  std::vector<Source> sources;
  std::vector<std::weak_ptr<Session>> sessions;
  std::set<std::string> seen;
  for (const auto& item : list) {
    Keys(item,{"src","headers","sessionId"});
    Source source{Parse(item.at("src")), MediaHeaders(item.value("headers",Json::object()),grant_.network),
                  item.value("sessionId","")};
    Require(seen.insert(MediaKey(source.url)).second);
    Require(!item.contains("sessionId") || !source.handle.empty());
    Require(MediaHost(grant_,source.url),"host_not_allowed");
    if (!source.handle.empty()) {
      Require(grant_.cookie_media.count(source.url.Origin()),"host_not_allowed");
      auto session=Find(source.handle);
      session->Check(source.url);
      if (current) sessions.emplace_back(session);
    }
    sources.push_back(std::move(source));
  }
  // Retain no URL or cookie in the control path. Clearing either network
  // session invalidates control even while buffered frames can still render.
  if (current) *current=[self=shared_from_this(),sessions=std::move(sessions)] {
    self->Active();
    for (const auto& ref:sessions) {
      auto session=ref.lock();
      Require(session && session->live,"closed");
      if (session->persistent) session->Lock([]{});
    }
  };
  // One read cursor per player. No browser, global proxy or disk cache.
  return [self=shared_from_this(), sources=std::move(sources), index=size_t{0}, total=uint64_t{0}]
         (uint64_t offset,uint32_t count) mutable -> Range {
    Require(count && count<=1024*1024 && offset <= (uint64_t{1} << 40));
    for (; index<sources.size(); ++index) {
      self->Active();
      const auto& source=sources[index];
      Request request{source.url, "GET", "", source.headers, count};
      request.headers["Range"]="bytes="+std::to_string(offset)+"-"+std::to_string(offset+count-1);
      auto session=source.handle.empty() ? nullptr : self->Find(source.handle);
      auto check=[&] {
        self->Active();
        Require(MediaHost(self->grant_,request.url),"host_not_allowed");
        if (session) session->Lock([&]{ session->Check(request.url); });
      };
      try {
        for (int hop=0; hop<=4; ++hop) {
          check();
          if (session) {
            std::lock_guard<std::mutex> lock(self->lock_);
            request.headers.erase("Cookie");
            auto cookie=session->GetHeader(request.url);
            if (!cookie.empty()) request.headers["Cookie"]=cookie;
          }
          auto reply=Send(request,check);
          if (reply.status>=300 && reply.status<400) {
            auto next=Redirect(request.url,reply.location);
            MediaKey(next);
            // Changing origins requires its own explicitly bound source.
            Require(next.Origin()==source.url.Origin(),"host_not_allowed");
            request.url=std::move(next);
            continue;
          }
          auto data=Chunk(std::move(reply),offset,count);
          Require(!total || total==data.total,"invalid_response");
          total=data.total;
          check();
          return data;
        }
        throw Denied{"host_not_allowed"};
      } catch (const Denied& d) {
        std::string code=d.code;
        if (code!="network_error" && code!="invalid_response") throw;
      }
    }
    throw Denied{"network_error"};
  };
}
}  // namespace phub::media
