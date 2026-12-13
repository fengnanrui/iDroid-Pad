// SPDX-License-Identifier: GPL-3.0-or-later

// A file-event stream for the iOS daemon, backed by inotify on the guest's writable
// user directories. ABI numbers and record fields: XNU bsd/sys/fsevents.h and
// bsd/vfs/vfs_fsevents.c. The host PID of a file writer is not reported to the guest.
#include <dirent.h>
#include <fcntl.h>
#include <poll.h>
#include <pthread.h>
#include <sys/inotify.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <array>
#include <atomic>
#include <cstdio>
#include <cstring>
#include <map>
#include <mutex>
#include <string>
#include <string_view>

#include "darwin.h"
#include "log.h"
#include "path.h"
#include "trap.h"

namespace idroid { extern char g_exe_path[1024]; }

namespace idroid::trap {
int32_t volume_dev(const char* host_path);

namespace {
namespace d = darwin;

constexpr uint32_t kClone = 0x80187301;
constexpr uint32_t kDeviceFilter = 0x800c7364;
constexpr uint32_t kWantCompact = 0x20007365;
constexpr uint32_t kWantExtended = 0x20007366;
constexpr uint32_t kGetCurrentId = 0x40087367;
constexpr uint16_t kEnd = 0xb33f;
constexpr int32_t kDropped = 999;
constexpr uint32_t kMask = IN_CREATE | IN_DELETE | IN_MOVED_FROM | IN_MOVED_TO |
                          IN_CLOSE_WRITE | IN_ATTRIB | IN_ONLYDIR | IN_EXCL_UNLINK;

std::mutex g_lock;
int g_device = -1;
uint64_t g_stream = 0;
bool g_compact = false;
std::array<int32_t, 256> g_excluded{};
uint32_t g_excluded_count = 0;
std::atomic<uint64_t> g_latest{0};

struct Monitor {
  int notify;
  int output;
  std::array<uint8_t, 16> types;
  std::map<int, std::string> directories;
  bool dropped = false;
};

bool daemon() {
  return strcmp(g_exe_path, "/usr/libexec/fseventsd") == 0;
}

uint64_t cookie(int fd) {
  uint64_t value = 0;
  socklen_t size = sizeof value;
  return getsockopt(fd, SOL_SOCKET, SO_COOKIE, &value, &size) == 0 ? value : 0;
}

void watch(Monitor& monitor, const std::string& name, int fd) {
  DIR* dir = fdopendir(fd);
  if (!dir) {
    close(fd);
    monitor.dropped = true;
    return;
  }
  char handle[64];
  snprintf(handle, sizeof handle, "/proc/self/fd/%d", fd);
  const int key = inotify_add_watch(monitor.notify, handle, kMask);
  if (key < 0) {
    monitor.dropped = true;
    closedir(dir);
    return;
  }
  monitor.directories[key] = name;
  while (const dirent* entry = readdir(dir)) {
    if (entry->d_name[0] == '.' &&
        (!strcmp(entry->d_name, ".") || !strcmp(entry->d_name, "..") ||
         !strcmp(entry->d_name, ".fseventsd"))) continue;
    if (entry->d_type != DT_DIR && entry->d_type != DT_UNKNOWN) continue;
    int child = openat(fd, entry->d_name, O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (child >= 0) watch(monitor, name + '/' + entry->d_name, child);
  }
  closedir(dir);
}

void forget(Monitor& monitor, const std::string& name) {
  for (auto it = monitor.directories.begin(); it != monitor.directories.end();) {
    if (it->second == name || (it->second.starts_with(name) && it->second[name.size()] == '/')) {
      inotify_rm_watch(monitor.notify, it->first);
      it = monitor.directories.erase(it);
    } else {
      ++it;
    }
  }
}

struct Record {
  std::array<uint8_t, 2048> bytes{};
  size_t size = 0;

  void write(const void* data, size_t length) {
    memcpy(bytes.data() + size, data, length);
    size += length;
  }

  template <typename T> void put(T value) { write(&value, sizeof value); }
  void field(uint16_t type, const void* data, uint16_t length) {
    put(type);
    put(length);
    write(data, length);
  }
  template <typename T> void field(uint16_t type, T value) { field(type, &value, sizeof value); }
};

bool send_record(const Monitor& monitor, const Record& record) {
  return send(monitor.output, record.bytes.data(), record.size, MSG_NOSIGNAL | MSG_DONTWAIT) ==
         static_cast<ssize_t>(record.size);
}

bool send_dropped(const Monitor& monitor) {
  Record record;
  record.put(kDropped);
  record.put(int32_t{0});
  record.put(kEnd);
  return send_record(monitor, record);
}

void send_event(Monitor& monitor, const std::string& host_name, int32_t type, bool directory) {
  if (monitor.types[type] != 1) return;
  const std::string_view name = std::string_view(host_name).substr(path::root_len());
  if (name.size() >= 1024) {
    monitor.dropped = true;
    return;
  }
  const int32_t device = volume_dev(host_name.c_str());
  bool compact;
  {
    std::lock_guard lock(g_lock);
    const auto end = g_excluded.begin() + g_excluded_count;
    if (std::find(g_excluded.begin(), end, device) != end) return;
    compact = g_compact;
  }
  if (monitor.dropped && !send_dropped(monitor)) return;
  struct stat metadata{};
  lstat(host_name.c_str(), &metadata);
  const uint32_t mode = metadata.st_mode ? metadata.st_mode : directory ? S_IFDIR : S_IFREG;
  uint64_t timestamp;
  asm volatile("isb; mrs %0, cntvct_el0" : "=r"(timestamp));
  Record record;
  record.put(type);
  record.put(int32_t{0});
  record.field(2, name.data(), static_cast<uint16_t>(name.size() + 1));
  // Compact fields are the same values without the individual argument headers.
  if (compact) {
    Record info;
    info.put(uint64_t{metadata.st_ino});
    info.put(device);
    info.put(mode);
    info.put(uint32_t{501});
    info.put(uint32_t{0});
    record.field(12, info.bytes.data(), static_cast<uint16_t>(info.size));
  } else {
    record.field(9, device);
    record.field(7, uint64_t{metadata.st_ino});
    record.field(10, mode);
    record.field(8, uint32_t{501});
    record.field(11, uint32_t{0});
  }
  record.field(5, timestamp);
  record.put(kEnd);
  monitor.dropped = !send_record(monitor, record);
  if (!monitor.dropped) g_latest.store(timestamp, std::memory_order_relaxed);
}

void* monitor_files(void* arg) {
  auto* monitor = static_cast<Monitor*>(arg);
  for (const char* guest : {"/private/var/mobile/Containers", "/private/var/mobile/Media"}) {
    char full_name[path::kMax];
    if (path::resolve(guest, true, full_name)) continue;
    const std::string_view full(full_name);
    const auto root = std::string_view(path::root(), path::root_len());
    if (!full.starts_with(root) || full.size() <= root.size() || full[root.size()] != '/') continue;
    const int fd = open(full_name, O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
    if (fd >= 0) watch(*monitor, full_name, fd);
  }
  ILOG(kLoad, "fsevents: monitoring %zu directories", monitor->directories.size());
  pollfd poll_fds[] = {{monitor->notify, POLLIN, 0}, {monitor->output, 0, 0}};
  alignas(inotify_event) uint8_t data[16384];
  for (;;) {
    const int ready = poll(poll_fds, 2, -1);
    if (ready < 0 && errno == EINTR) continue;
    if (ready <= 0 || poll_fds[1].revents || (poll_fds[0].revents & (POLLHUP | POLLERR))) break;
    const ssize_t length = read(monitor->notify, data, sizeof data);
    if (length <= 0) continue;
    for (size_t offset = 0; offset + sizeof(inotify_event) <= static_cast<size_t>(length);) {
      const auto& event = *reinterpret_cast<const inotify_event*>(data + offset);
      offset += sizeof event + event.len;
      if (offset > static_cast<size_t>(length)) break;
      if (event.mask & IN_Q_OVERFLOW) { monitor->dropped = true; continue; }
      if (event.mask & IN_IGNORED) { monitor->directories.erase(event.wd); continue; }
      auto found = monitor->directories.find(event.wd);
      if (found == monitor->directories.end() || !event.len) continue;
      const std::string name = found->second + '/' + event.name;
      const bool directory = event.mask & IN_ISDIR;
      if (directory && (event.mask & (IN_CREATE | IN_MOVED_TO))) {
        const int fd = open(name.c_str(), O_DIRECTORY | O_RDONLY | O_CLOEXEC | O_NOFOLLOW);
        if (fd >= 0) watch(*monitor, name, fd);
      }
      if (directory && (event.mask & (IN_DELETE | IN_MOVED_FROM))) forget(*monitor, name);
      // A move across watched paths is a removal and an appearance. We do not
      // guess the destination when one side is outside the watched directories.
      if (event.mask & (IN_DELETE | IN_MOVED_FROM)) send_event(*monitor, name, 1, directory);
      if (event.mask & (IN_CREATE | IN_MOVED_TO)) send_event(*monitor, name, directory ? 7 : 0, directory);
      if (event.mask & IN_CLOSE_WRITE) send_event(*monitor, name, 4, directory);
      if (event.mask & IN_ATTRIB) send_event(*monitor, name, 2, directory);
    }
  }
  close(monitor->output);
  close(monitor->notify);
  delete monitor;
  std::lock_guard lock(g_lock);
  g_stream = 0;
  return nullptr;
}

Sys clone_stream(uint64_t argument) {
  struct Arguments {
    uint64_t event_list;
    int32_t count;
    int32_t depth;
    uint64_t result;
  } args{};
  if (!copy_in(&args, argument, sizeof args)) return Sys::fail(d::EFAULT_);
  if (args.count <= 0 || args.count > 256 || args.depth <= 0) return Sys::fail(d::EINVAL_);
  if (g_stream) return Sys::fail(d::EBUSY_);
  std::array<uint8_t, 16> types{};
  if (!copy_in(types.data(), args.event_list, std::min<size_t>(args.count, types.size())))
    return Sys::fail(d::EFAULT_);
  int pair[2];
  if (socketpair(AF_UNIX, SOCK_SEQPACKET | SOCK_CLOEXEC, 0, pair) < 0) return Sys::fail(d::err(errno));
  const int notify = inotify_init1(IN_NONBLOCK | IN_CLOEXEC);
  if (notify < 0) {
    const int err = errno;
    close(pair[0]);
    close(pair[1]);
    return Sys::fail(d::err(err));
  }
  if (!copy_out(args.result, pair, sizeof(int))) {
    close(pair[0]);
    close(pair[1]);
    close(notify);
    return Sys::fail(d::EFAULT_);
  }
  g_stream = cookie(pair[0]);
  g_compact = false;
  g_excluded_count = 0;
  g_latest.store(0, std::memory_order_relaxed);
  auto* monitor = new Monitor{notify, pair[1], types, {}, false};
  pthread_t thread;
  if (const int err = pthread_create(&thread, nullptr, monitor_files, monitor)) {
    g_stream = 0;
    delete monitor;
    close(pair[0]);
    close(pair[1]);
    close(notify);
    return Sys::fail(d::err(err));
  }
  pthread_detach(thread);
  return Sys::ok();
}

}  // namespace

Sys fsevents_open(int flags) {
  if (!daemon()) return Sys::fail(d::EACCES_);
  const int fd = open("/dev/null", O_RDONLY | (flags & O_CLOEXEC));
  if (fd < 0) return Sys::fail(d::err(errno));
  std::lock_guard lock(g_lock);
  g_device = fd;
  return Sys::ok(fd);
}

bool fsevents_ioctl(int fd, uint32_t command, uint64_t argument, Sys* out) {
  if ((command & 0xff00) != 0x7300 || !daemon()) return false;
  std::lock_guard lock(g_lock);
  if (command == kClone && fd == g_device) {
    *out = clone_stream(argument);
    return true;
  }
  if (!g_stream || cookie(fd) != g_stream) return false;
  switch (command) {
    case kWantCompact:
      g_compact = true;
      *out = Sys::ok();
      return true;
    case kWantExtended:
      *out = Sys::ok();  // We have no coalesced flags to return.
      return true;
    case kGetCurrentId: {
      const uint64_t latest = g_latest.load(std::memory_order_relaxed);
      *out = copy_out(argument, &latest, sizeof latest) ? Sys::ok() : Sys::fail(d::EFAULT_);
      return true;
    }
    case kDeviceFilter: {
      uint32_t count;
      uint64_t addresses;
      if (!copy_in(&count, argument, sizeof count) ||
          !copy_in(&addresses, argument + sizeof count, sizeof addresses)) {
        *out = Sys::fail(d::EFAULT_);
      } else if (count > g_excluded.size()) {
        *out = Sys::fail(d::EINVAL_);
      } else {
        std::array<int32_t, 256> excluded{};
        if (count && !copy_in(excluded.data(), addresses, count * sizeof(int32_t))) {
          *out = Sys::fail(d::EFAULT_);
        } else {
          g_excluded = excluded;
          g_excluded_count = count;
          *out = Sys::ok();
        }
      }
      return true;
    }
  }
  return false;
}

}  // namespace idroid::trap
