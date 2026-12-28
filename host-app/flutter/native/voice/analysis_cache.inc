// A private sequential journal beside a finalized video. Readers never pass a
// file name from Flutter. Records contain scores or labels, not media bytes.
#include <algorithm>
#include <cmath>
#include <cstdio>
#include <cstring>
#include <memory>
#include <locale>
#include <sstream>
#include <utility>
#include <fcntl.h>
#ifdef _WIN32
#include <io.h>
#else
#include <sys/stat.h>
#include <sys/file.h>
#include <unistd.h>
#endif

namespace {
using ScoreRow=std::array<float,7>;
namespace checkpoint {
using File=std::unique_ptr<FILE,decltype(&std::fclose)>;
constexpr size_t maxPlan=1+64*33;
constexpr long maxFile=128*1024*1024;

File Open(const std::string& path,bool update) {
  FILE* result=nullptr;
#ifdef _WIN32
  auto name=std::filesystem::u8path(path);
  auto handle=CreateFileW(name.c_str(),update ? GENERIC_READ|GENERIC_WRITE : GENERIC_READ,
      update ? FILE_SHARE_READ : FILE_SHARE_READ|FILE_SHARE_WRITE|FILE_SHARE_DELETE,
      nullptr,update ? OPEN_ALWAYS : OPEN_EXISTING,FILE_FLAG_OPEN_REPARSE_POINT,nullptr);
  if (handle!=INVALID_HANDLE_VALUE) {
    BY_HANDLE_FILE_INFORMATION info{};
    if (GetFileType(handle)==FILE_TYPE_DISK && GetFileInformationByHandle(handle,&info) &&
        info.nNumberOfLinks==1 && !(info.dwFileAttributes&(FILE_ATTRIBUTE_REPARSE_POINT|FILE_ATTRIBUTE_DIRECTORY))) {
      auto fd=_open_osfhandle(reinterpret_cast<intptr_t>(handle),_O_BINARY|(update?_O_RDWR:_O_RDONLY));
      if (fd>=0) {
        handle=INVALID_HANDLE_VALUE;
        result=_fdopen(fd,update?"r+b":"rb");
        if (!result) _close(fd);
      }
    }
    if (handle!=INVALID_HANDLE_VALUE) CloseHandle(handle);
  }
#else
  int fd=open(path.c_str(),O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK|(update ? O_CREAT|O_RDWR : O_RDONLY),0600);
  if (fd>=0) {
    struct stat info{};
    if (fstat(fd,&info)==0 && S_ISREG(info.st_mode) && info.st_nlink==1 &&
        (!update || flock(fd,LOCK_EX|LOCK_NB)==0))
      result=fdopen(fd,update?"r+b":"rb");
    if (!result) close(fd);
  }
#endif
  return File(result,std::fclose);
}

using Identity=std::array<uint64_t,4>;
Identity Identify(const char* name) {
  Identity id{};
  auto input=Open(name,false);
  if (!input) throw std::runtime_error("missing media");
#ifdef _WIN32
  BY_HANDLE_FILE_INFORMATION info{};
  auto h=reinterpret_cast<HANDLE>(_get_osfhandle(_fileno(input.get())));
  if (!GetFileInformationByHandle(h,&info)) throw std::runtime_error("media identity");
  id={info.dwVolumeSerialNumber,(uint64_t(info.nFileIndexHigh)<<32)|info.nFileIndexLow,
      (uint64_t(info.nFileSizeHigh)<<32)|info.nFileSizeLow,
      (uint64_t(info.ftLastWriteTime.dwHighDateTime)<<32)|info.ftLastWriteTime.dwLowDateTime};
#else
  struct stat st{};
  if (fstat(fileno(input.get()),&st)) throw std::runtime_error("media identity");
#ifdef __APPLE__
  auto modified=st.st_mtimespec;
#else
  auto modified=st.st_mtim;
#endif
  id={uint64_t(st.st_dev),uint64_t(st.st_ino),uint64_t(st.st_size),
      uint64_t(modified.tv_sec)*1000000000+uint64_t(modified.tv_nsec)};
#endif
  return id;
}

void Truncate(FILE* f,long offset) {
  if (offset<0 || std::fseek(f,offset,SEEK_SET)!=0) throw std::runtime_error("seek");
#ifdef _WIN32
  if (_chsize_s(_fileno(f),offset)) throw std::runtime_error("resize");
#else
  if (ftruncate(fileno(f),offset)) throw std::runtime_error("resize");
#endif
}

bool Valid(const std::string& plan) {
  if (plan.empty() || plan.size()>maxPlan || (plan.size()-1)%64 ||
      (plan[0]!='0' && plan[0]!='1') || plan=="0" ||
      plan.find_first_not_of("0123456789abcdef",1)!=std::string::npos) return false;
  for (size_t i=65;i<plan.size();i+=64)
    if (plan.compare(i-64,64,plan,i,64)>=0) return false;
  return true;
}

// Non-cryptographic checksum detects partial writes. Access and permissions
// are checked independently by the native library before any worker starts.
uint32_t Sum(const void* bytes,size_t n,uint32_t state=2166136261u) {
  auto data=static_cast<const uint8_t*>(bytes);
  for (size_t i=0;i<n;++i) state=(state^data[i])*16777619u;
  return state;
}
struct Header {
  // Increment when changing the pinned tagger, sampling or RGB transform.
  uint64_t version=0x5048554256430001ULL;
  Identity video{},audio{};
  int64_t duration=0;
  char plan[maxPlan+7]{};
};
bool ReadHeader(FILE* file,const char* video,const char* audio,Header& h) {
  uint32_t sum=0;
  return file && std::fread(&h,1,sizeof(h),file)==sizeof(h) &&
    std::fread(&sum,1,sizeof(sum),file)==sizeof(sum) && sum==Sum(&h,sizeof(h)) &&
    h.version==Header{}.version && h.duration>0 && h.duration<=86400000 &&
    !h.plan[maxPlan] && Valid(h.plan) && h.video==Identify(video) && h.audio==Identify(audio);
}
// Write the next event stream to the inactive slot. The atomic curve file
// publishes its slot; cancelling or failing never overwrites the active one.
struct EventLog {
  std::string paths[2];
  File stream{nullptr,std::fclose};
  std::ostringstream page;
  int slot=-1;
  int count=0;
  int64_t duration;
  explicit EventLog(const char* video,int64_t ms):duration(ms) {
    for (int i=0;i<2;++i) paths[i]=std::string(video)+".events-"+std::to_string(i)+".jsonl";
    page.imbue(std::locale::classic());
    page.precision(9);
  }
  void Begin(int next) {
    if (slot!=-1 || (next!=0 && next!=1)) throw std::runtime_error("event slot");
    stream=Open(paths[next],true);
    if (!stream) throw std::runtime_error("event file");
    slot=next;
    Truncate(stream.get(),0);
  }
  void Flush() {
    if (!count) return;
    page<<"]\n";
    auto bytes=page.str();
    if (!page || std::fwrite(bytes.data(),1,bytes.size(),stream.get())!=bytes.size())
      throw std::runtime_error("event write");
    page.str("");
    count=0;
  }
  void Append(int64_t from,int64_t to,double db,const ScoreRow& scores) {
    if (!stream || (from+to)/2>duration) return;
    constexpr const char* names[]={"wailMoan","groan","whimper","whispering","speech","breathing","snoring"};
    page<<(count ? ',' : '[')<<"{\"startMs\":"<<from<<",\"endMs\":"<<to<<",\"centerMs\":"
        <<(from+to)/2<<",\"rmsDbfs\":"<<db<<",\"scores\":{";
    for (size_t i=0;i<scores.size();++i)
      page<<(i?",\"":"\"")<<names[i]<<"\":"<<scores[i];
    page<<"}}";
    if (++count==256) Flush();
  }
  void Seal() {
    if (!stream) throw std::runtime_error("missing events");
    Flush();
    if (std::fclose(stream.release())!=0) throw std::runtime_error("event close");
  }
  void Remove(int i) noexcept {
#ifdef _WIN32
    try { DeleteFileW(std::filesystem::u8path(paths[i]).c_str()); } catch (...) {}
#else
    std::remove(paths[i].c_str());
#endif
  }
  void Commit(bool hasAudio) {
    stream.reset();
    for (int i=0;i<2;++i) if (!hasAudio || i!=slot) Remove(i);
    slot=-1;
  }
  ~EventLog() {
    stream.reset();
    if (slot>=0) Remove(slot);
  }
};

struct Journal {
  EventLog events;
  File file;
  bool reading=false;
  unsigned pending=0;
  explicit Journal(const char* video,const char* audio,const std::string& plan,int64_t ms,bool resume)
      :events(video,ms),file(Open(std::string(video)+".analysis-partial",true)) {
    if (!file || !Valid(plan) || ms<1 || ms>86400000) throw std::runtime_error("analysis plan");
    Header h{};
    auto f=file.get();
    if (resume) {
      if (!ReadHeader(f,video,audio,h) || h.duration!=ms || plan!=h.plan)
        throw std::runtime_error("stale analysis");
      reading=true;
      return;
    }
    h.video=Identify(video);
    h.audio=Identify(audio);
    h.duration=ms;
    std::memcpy(h.plan,plan.data(),plan.size());
    auto sum=Sum(&h,sizeof(h));
    Truncate(f,0);
    if (std::fwrite(&h,1,sizeof(h),f)!=sizeof(h) ||
        std::fwrite(&sum,1,sizeof(sum),f)!=sizeof(sum) || std::fflush(f))
      throw std::runtime_error("analysis header");
  }
  // The order is deterministic: brightness, decoded audio windows, then
  // hooks sorted by digest. A torn or mismatched record ends the reusable prefix.
  size_t Get(uint32_t track,uint64_t pos,void* data,size_t cap) {
    if (!reading) return 0;
    auto f=file.get();
    long offset=std::ftell(f);
    std::array<uint32_t,4> row{};
    uint32_t sum=0;
    if (offset>=0 && offset<maxFile && std::fread(row.data(),1,sizeof(row),f)==sizeof(row) &&
        row[0]==track && row[1]==uint32_t(pos) && row[2]==uint32_t(pos>>32) &&
        row[3]>0 && row[3]<=cap && std::fread(data,1,row[3],f)==row[3] &&
        std::fread(&sum,1,sizeof(sum),f)==sizeof(sum) &&
        sum==Sum(data,row[3],Sum(row.data(),sizeof(row)))) return row[3];
    Truncate(f,offset);
    reading=false;
    return 0;
  }
  void Put(uint32_t track,uint64_t pos,const void* data,size_t n) {
    auto f=file.get();
    auto offset=std::ftell(f);
    if (reading || offset<0 || offset>=maxFile) throw std::runtime_error("invalid analysis position");
    std::array<uint32_t,4> row{track,uint32_t(pos),uint32_t(pos>>32),uint32_t(n)};
    auto sum=Sum(data,n,Sum(row.data(),sizeof(row)));
    if (std::fwrite(row.data(),1,sizeof(row),f)!=sizeof(row) ||
        std::fwrite(data,1,n,f)!=n || std::fwrite(&sum,1,sizeof(sum),f)!=sizeof(sum) ||
        (++pending%16==0 && std::fflush(f))) throw std::runtime_error("write analysis");
  }
};
}
}

int phub_analysis_plan(const char* video,const char* audio,char* out,size_t capacity) {
  try {
    if (!video || !audio || !out) return 0;
    auto file=checkpoint::Open(std::string(video)+".analysis-partial",false);
    checkpoint::Header h{};
    if (!checkpoint::ReadHeader(file.get(),video,audio,h)) return 0;
    auto n=std::strlen(h.plan);
    if (n>=capacity) return 0;
    std::memcpy(out,h.plan,n+1);
    return 1;
  } catch (...) { return 0; }
}
void* phub_analysis_open(const char* video,const char* audio,const char* plan,int64_t duration,int resume) {
  try {
    if (!video || !audio || !plan) return nullptr;
    return new checkpoint::Journal(video,audio,plan,duration,resume!=0);
  } catch (...) { return nullptr; }
}
int phub_events_begin(void* journal,int slot) {
  if (!journal) return 0;
  try {
    static_cast<checkpoint::Journal*>(journal)->events.Begin(slot);
    return 1;
  } catch (...) { return 0; }
}
int phub_events_seal(void* journal) {
  if (!journal) return 0;
  try {
    static_cast<checkpoint::Journal*>(journal)->events.Seal();
    return 1;
  } catch (...) { return 0; }
}
void phub_events_commit(void* journal,int has_audio) {
  if (journal) static_cast<checkpoint::Journal*>(journal)->events.Commit(has_audio!=0);
}
void phub_analysis_close(void* journal) {
  delete static_cast<checkpoint::Journal*>(journal);
}
int phub_analysis_read(void* journal,int track,int64_t ms,double* value,char* label) {
  try {
    if (!journal || track<0 || track>32 || ms<0 || !value || !label) return -1;
    uint8_t bytes[sizeof(double)+240]{};
    auto n=static_cast<checkpoint::Journal*>(journal)->Get(track,ms,bytes,sizeof(bytes));
    if (!n) return 0;
    if (n<sizeof(double)) return -1;
    std::memcpy(value,bytes,sizeof(double));
    if (!(*value>=0 && *value<=1)) return -1;
    std::memcpy(label,bytes+sizeof(double),n-sizeof(double));
    label[n-sizeof(double)]=0;
    return 1;
  } catch (...) { return -1; }
}
int phub_analysis_write(void* journal,int track,int64_t ms,double value,const char* label) {
  try {
    if (!journal || track<0 || track>32 || ms<0 || !(value>=0 && value<=1) || !label) return 0;
    auto length=std::strlen(label);
    if (length>240) return 0;
    uint8_t bytes[sizeof(double)+240]{};
    std::memcpy(bytes,&value,sizeof(double));
    std::memcpy(bytes+sizeof(double),label,length);
    static_cast<checkpoint::Journal*>(journal)->Put(track,ms,bytes,sizeof(double)+length);
    return 1;
  } catch (...) { return 0; }
}
