// Included by account.cpp in namespace phub::local. Use the host network
// route, but never its API credentials, cookies or automatic authentication.
namespace {
void ValidateSearchAddress(const std::string& url) {
  if (url.size() > 512 || url.compare(0,8,"https://") != 0 ||
      url.find_first_of("\\?#@") != url.npos ||
      std::any_of(url.begin(),url.end(),[](unsigned char c) { return c <= 32 || c == 127; }))
    throw Failure{"invalid"};
  auto wide = Wide(url);
  URL_COMPONENTS parts{};
  parts.dwStructSize = sizeof(parts);
  parts.dwHostNameLength = parts.dwUrlPathLength = static_cast<DWORD>(-1);
  if (!WinHttpCrackUrl(wide.c_str(),0,0,&parts) || parts.nScheme != INTERNET_SCHEME_HTTPS ||
      !parts.dwHostNameLength || !parts.nPort) throw Failure{"invalid"};
}

struct SearchTurn {
  const std::string& owner;
  const SearchConfig& config;
  const std::atomic<bool>& cancelled;
  bool sent = false;

  bool Current() const {
    if (cancelled) return false;
    const auto now = SearchConfig::Load(owner);
    return now.enabled && now.revision == config.revision && now.address == config.address;
  }
  static ptrdiff_t Exchange(void* ctx,const uint8_t* data,size_t len,uint8_t* out,size_t cap) {
    try {
      auto& self = *static_cast<SearchTurn*>(ctx);
      const auto message = Json::parse(data,data+len);
      if (self.sent || message.at("op")!="web_search" || !self.Current()) return -1;
      self.sent = true;
      auto query = message.at("query").get<std::string>();
      if (query.empty() || query.size()>480) return -1;
      const auto endpoint = self.config.Endpoint();
      const auto path = Wide(endpoint.substr(endpoint.find('/', 8))) + L"?q=" + Wide(EscapeCursor(query)) + L"&format=json";
      Connection server(Wide(self.config.address),nullptr,3000);
      Internet request(WinHttpOpenRequest(server.connection.get(),L"GET",path.c_str(),nullptr,nullptr,
          nullptr,WINHTTP_FLAG_SECURE),WinHttpCloseHandle);
      DWORD disabled = WINHTTP_DISABLE_REDIRECTS | WINHTTP_DISABLE_COOKIES | WINHTTP_DISABLE_AUTHENTICATION;
      Network(request && WinHttpSetOption(request.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)));
      const auto deadline = GetTickCount64()+3000;
      Network(self.Current() && WinHttpSendRequest(request.get(),L"Accept: application/json\r\n",
          static_cast<DWORD>(-1),nullptr,0,0,0) && WinHttpReceiveResponse(request.get(),nullptr));
      DWORD status=0, size=sizeof(status);
      Network(WinHttpQueryHeaders(request.get(),WINHTTP_QUERY_STATUS_CODE|WINHTTP_QUERY_FLAG_NUMBER,
          nullptr,&status,&size,nullptr) && status==200);
      size_t total=0;
      const auto limit=std::min<size_t>(cap,256*1024);
      while (!self.cancelled && GetTickCount64()<deadline) {
        DWORD count=0;
        uint8_t extra=0;
        Network(WinHttpReadData(request.get(),total<limit ? out+total : &extra,
            total<limit ? static_cast<DWORD>(limit-total) : 1,&count));
        if (!count) return self.Current() ? static_cast<ptrdiff_t>(total) : -1;
        total+=count;
        if (total>limit) return -1;
      }
    } catch (...) {}
    return -1;
  }
};
}

SearchConfig SearchConfig::Load(const std::string& owner) {
  auto data = SearchSettings(owner);
  if (data.empty()) return {};
  auto doc = Json::parse(data);
  SearchConfig config{doc.at("address").get<std::string>(),doc.at("revision").get<std::string>(),
                      doc.at("enabled").get<bool>()};
  if (config.enabled || !config.address.empty()) ValidateSearchAddress(config.address);
  if (config.revision.empty()) throw Failure{"invalid"};
  return config;
}

std::string SearchConfig::Endpoint() const {
  if (!enabled) return {};
  auto url = address;
  while (!url.empty() && url.back() == '/') url.pop_back();
  if (url.find('/', 8) == url.npos || url.compare(url.size() - 7, 7, "/search")) url += "/search";
  return url;
}

bool SearchConfig::Save(const std::string& owner,const std::string& url,bool on) {
  try { if (on || !url.empty()) ValidateSearchAddress(url); }
  catch (Failure) { return false; }
  SearchConfig next{url,Scope(),on};
  const auto data=Json{{"address",url},{"revision",next.revision},{"enabled",on}}.dump();
  SearchSettings(owner,&data);
  *this=std::move(next);
  return true;
}

std::string RigSearch::Lookup(const std::string& owner,const std::string& kind,const std::string& text,
                              const std::atomic<bool>& cancelled) noexcept {
  try {
    if (cancelled || text.empty()) return {};
    const auto config=SearchConfig::Load(owner);
    if (!config.enabled) return {};
    const auto key=config.revision+"|"+kind+"|"+text;
    if (kind!="chat" && key==previous_) return context_;
    SearchTurn turn{owner,config,cancelled};
    const auto input=Json{{"mode","search"},{"kind",kind},{"enabled",true},{"text",text}}.dump();
    std::vector<uint8_t> out(16384);
    auto n=phub_rig_run(reinterpret_cast<const uint8_t*>(input.data()),input.size(),&turn,
                        SearchTurn::Exchange,out.data(),out.size());
    if (n<=0 || static_cast<size_t>(n)>out.size() || !turn.Current()) return {};
    auto result=Json::parse(out.begin(),out.begin()+n).at("context").get<std::string>();
    if (kind!="chat") { previous_=key; context_=result; }
    return result;
  } catch (...) { return {}; }
}
