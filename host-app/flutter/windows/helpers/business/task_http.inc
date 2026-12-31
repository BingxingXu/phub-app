// Included from account.cpp. Async WinHTTP lets the worker cancel an actual
// pending send/receive/read, including a long-running image generation.
namespace {
class TaskHttp {
  const std::atomic<bool>& cancelled_;
  Connection server_;
  Internet request_{nullptr,WinHttpCloseHandle};
  std::mutex lock_;
  std::condition_variable signal_;
  DWORD status_=0,count_=0;
  uint8_t buffer_[16384]{};

  static void CALLBACK Notify(HINTERNET,DWORD_PTR context,DWORD status,void*,DWORD size) {
    auto* self=reinterpret_cast<TaskHttp*>(context);
    if (!self || status==WINHTTP_CALLBACK_STATUS_HANDLE_CREATED) return;
    std::lock_guard<std::mutex> guard(self->lock_);
    self->status_=status;
    self->count_=size;
    self->signal_.notify_one();
  }
  DWORD Wait(DWORD expected) {
    std::unique_lock<std::mutex> guard(lock_);
    while (!status_ && !cancelled_) signal_.wait_for(guard,std::chrono::milliseconds(20));
    if (cancelled_) throw Failure{"cancelled"};
    Network(status_==expected);
    status_=0;
    return count_;
  }
 public:
  TaskHttp(const std::wstring& url,const std::wstring& path,const wchar_t* method,int timeout,
           const std::atomic<bool>& cancelled)
      :cancelled_(cancelled),server_(url,nullptr,timeout,WINHTTP_FLAG_ASYNC) {
    request_.reset(WinHttpOpenRequest(server_.connection.get(),method,path.c_str(),nullptr,nullptr,nullptr,
                                      WINHTTP_FLAG_SECURE));
    DWORD disabled=WINHTTP_DISABLE_REDIRECTS|WINHTTP_DISABLE_COOKIES|WINHTTP_DISABLE_AUTHENTICATION;
    DWORD policy=WINHTTP_OPTION_REDIRECT_POLICY_NEVER;
    DWORD_PTR context=reinterpret_cast<DWORD_PTR>(this);
    Network(request_ && WinHttpSetOption(request_.get(),WINHTTP_OPTION_DISABLE_FEATURE,&disabled,sizeof(disabled)) &&
            WinHttpSetOption(request_.get(),WINHTTP_OPTION_REDIRECT_POLICY,&policy,sizeof(policy)) &&
            WinHttpSetOption(request_.get(),WINHTTP_OPTION_CONTEXT_VALUE,&context,sizeof(context)));
    Network(WinHttpSetStatusCallback(request_.get(),Notify,WINHTTP_CALLBACK_FLAG_HANDLES|
        WINHTTP_CALLBACK_FLAG_SENDREQUEST_COMPLETE|WINHTTP_CALLBACK_FLAG_HEADERS_AVAILABLE|
        WINHTTP_CALLBACK_FLAG_READ_COMPLETE|WINHTTP_CALLBACK_FLAG_REQUEST_ERROR,0)!=WINHTTP_INVALID_STATUS_CALLBACK);
  }
  ~TaskHttp() {
    // The last callback acknowledges that the context and buffers can go away.
    request_.reset();
    std::unique_lock<std::mutex> guard(lock_);
    signal_.wait(guard,[this]{return status_==WINHTTP_CALLBACK_STATUS_HANDLE_CLOSING;});
  }
  DWORD Send(const std::wstring& headers,void* data,DWORD size) {
    if (cancelled_) throw Failure{"cancelled"};
    Network(WinHttpSendRequest(request_.get(),headers.c_str(),static_cast<DWORD>(headers.size()),data,size,size,
                               reinterpret_cast<DWORD_PTR>(this))!=FALSE);
    Wait(WINHTTP_CALLBACK_STATUS_SENDREQUEST_COMPLETE);
    Network(WinHttpReceiveResponse(request_.get(),nullptr)!=FALSE);
    Wait(WINHTTP_CALLBACK_STATUS_HEADERS_AVAILABLE);
    DWORD status=0,length=sizeof(status);
    Network(WinHttpQueryHeaders(request_.get(),WINHTTP_QUERY_STATUS_CODE|WINHTTP_QUERY_FLAG_NUMBER,nullptr,
                                 &status,&length,nullptr)!=FALSE);
    return status;
  }
  void Limit(uint64_t max) {
    wchar_t value[32]{};
    DWORD size=sizeof(value);
    if (!WinHttpQueryHeaders(request_.get(),WINHTTP_QUERY_CONTENT_LENGTH,nullptr,value,&size,nullptr)) {
      Network(GetLastError()==ERROR_WINHTTP_HEADER_NOT_FOUND);
      return;
    }
    wchar_t* end=nullptr;
    if (std::wcstoull(value,&end,10)>max || !end || *end) throw Failure{"too_large"};
  }
  std::string_view Read() {
    if (cancelled_) throw Failure{"cancelled"};
    Network(WinHttpReadData(request_.get(),buffer_,sizeof(buffer_),nullptr)!=FALSE);
    return {reinterpret_cast<const char*>(buffer_),Wait(WINHTTP_CALLBACK_STATUS_READ_COMPLETE)};
  }
};
}

std::vector<uint8_t> RigDownload(const std::string& url,const std::atomic<bool>& cancelled) {
  if (!TaskImageUrl(url)) throw Failure{"image_origin"};
  constexpr size_t limit=12u<<20;
  TaskHttp request(Wide(url),Wide(url.substr(url.find('/',8))),L"GET",40000,cancelled);
  if (request.Send({},nullptr,0)!=200) throw Failure{"image_download"};
  request.Limit(limit);
  std::vector<uint8_t> bytes;
  for (;;) {
    const auto part=request.Read();
    if (part.empty()) break;
    if (bytes.size()+part.size()>limit) throw Failure{"too_large"};
    bytes.insert(bytes.end(),part.begin(),part.end());
  }
  if (bytes.size()<16) throw Failure{"invalid_image"};
  return bytes;
}
