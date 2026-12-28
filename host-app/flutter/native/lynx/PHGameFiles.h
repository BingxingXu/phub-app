#pragma once
#import <Foundation/Foundation.h>
#include <cerrno>
#include <fcntl.h>
#include <sys/stat.h>
#include <unistd.h>

namespace phub::game {
struct File {
  int fd;
  explicit File(int value) : fd(value) {}
  File(const File &) = delete;
  ~File() { if (fd >= 0) close(fd); }
};
inline int folder(int parent, const char *name, BOOL create) {
  if (parent < 0 || (create && mkdirat(parent,name,0700) && errno != EEXIST)) return -1;
  return openat(parent,name,O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_DIRECTORY);
}
inline NSData *readFile(int dir, NSString *name, NSUInteger limit = 1024*1024) {
  File f(openat(dir,name.UTF8String,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK));
  struct stat st;
  if (f.fd < 0 || fstat(f.fd,&st) || !S_ISREG(st.st_mode) || st.st_nlink != 1 ||
      st.st_size <= 0 || st.st_size > (off_t)limit) return nil;
  NSMutableData *data = [NSMutableData dataWithLength:(NSUInteger)st.st_size];
  for (NSUInteger pos=0; pos<data.length;) {
    ssize_t n = read(f.fd,(char *)data.mutableBytes+pos,data.length-pos);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) return nil;
    pos += n;
  }
  return data;
}
inline NSDictionary *preferences(NSURL *root, NSString *owner) {
  File base(open(root.fileSystemRepresentation,O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_DIRECTORY));
  File top(folder(base.fd,"PHub",NO));
  File chat(folder(top.fd,"Chat-v1",NO));
  File account(folder(chat.fd,owner.UTF8String,NO));
  NSData *bytes = readFile(account.fd,@"preferences.json",32*1024*1024);
  if (!bytes) return @{};
  id prefs = [NSJSONSerialization JSONObjectWithData:bytes options:0 error:nil];
  if (![prefs isKindOfClass:NSDictionary.class] || ![prefs[@"roles"] isKindOfClass:NSArray.class]) return @{};
  return prefs;
}
}  // namespace phub::game
