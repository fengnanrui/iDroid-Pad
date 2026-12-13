// SPDX-License-Identifier: GPL-3.0-or-later

#include "loader.h"
#include "identity.h"

#include <asm/hwcap.h>
#include <dirent.h>
#include <fcntl.h>
#include <sys/auxv.h>
#include <sys/mman.h>
#include <sys/random.h>
#include <sys/stat.h>
#include <unistd.h>

#include <algorithm>
#include <alloca.h>
#include <cstdio>
#include <cstring>
#include <string_view>
#include <utility>
#include <vector>

#include "cnt32.h"
#include "commpage.h"
#include "darwin.h"
#include "gpu.h"
#include "log.h"
#include "macho.h"
#include "path.h"
#include "signals.h"
#include "trap.h"
#include "vm.h"

namespace idroid::loader {

SharedCache g_cache;

namespace {

struct CacheMapping { uint64_t addr, size, file_off; uint32_t max_prot, init_prot; };

// Pre-parsed shared cache layout captured during the first full map_shared_cache() and
// inherited across fork(). Read-only/RX subcache segments + the read-only dynamic region
// stay mapped across exec_image(); only the writable segments (3 .dylddata files on iOS
// 27) are remapped fresh per process.
constexpr int kMaxWrFiles = 64;
constexpr int kMaxWrMaps = 256;
using vm::kMaxRoRanges;

struct WrMap {
  uint64_t addr, size, file_off;
  uint32_t init_prot;
  int file_idx;
};

char g_cache_dir[256];

const char* cache_base_name() {
  return identity::watch() ? "dyld_shared_cache_arm64e" : "dyld_shared_cache_arm64e_x1";
}

// The cache's main file as the guest names it: in g_cache_dir, wherever that is.
const char* cache_guest_path() {
  static char p[320];
  snprintf(p, sizeof p, "%s/%s", g_cache_dir, cache_base_name());
  return p;
}
char g_wr_files[kMaxWrFiles][path::kMax];
int g_nwr_files = 0;
WrMap g_wr_maps[kMaxWrMaps];
int g_nwr_maps = 0;
vm::Range g_ro_ranges[kMaxRoRanges];
int g_nro_ranges = 0;
bool g_cache_ready = false;
bool g_cache_overflow = false;

template <typename T>
T rd(const uint8_t* p) {
  T v;
  memcpy(&v, p, sizeof v);
  return v;
}

uint32_t be32(const uint8_t* p) { return (uint32_t(p[0]) << 24) | (uint32_t(p[1]) << 16) | (uint32_t(p[2]) << 8) | p[3]; }
uint64_t be64(const uint8_t* p) { return (uint64_t(be32(p)) << 32) | be32(p + 4); }

bool is_cache_file(const char* name) {
  const char* base = cache_base_name();
  const size_t n = strlen(base);
  if (strncmp(name, base, n) != 0 || (name[n] && name[n] != '.')) return false;
  const char* dot = strrchr(name, '.');
  if (!dot) return true;
  return strcmp(dot, ".atlas") != 0 && strcmp(dot, ".symbols") != 0 &&
         strcmp(dot, ".map") != 0 && strcmp(dot, ".json") != 0;
}

int to_host_prot(uint32_t p) {
  int r = 0;
  if (p & 1) r |= PROT_READ;
  if (p & 2) r |= PROT_WRITE;
  if (p & 4) r |= PROT_EXEC;
  return r;
}

void map_cache_file(const char* host_path, bool first) {
  int fd = open(host_path, O_RDONLY | O_CLOEXEC);
  if (fd < 0) fatal("open %s: %s", host_path, strerror(errno));
  uint8_t hdr[0x200];
  if (pread(fd, hdr, sizeof hdr, 0) != sizeof hdr || memcmp(hdr, "dyld_v1", 7) != 0) {
    close(fd);
    return;
  }
  int wr_file_idx = -1;
  uint32_t moff = rd<uint32_t>(hdr + 0x10), mcount = rd<uint32_t>(hdr + 0x14);
  for (uint32_t i = 0; i < mcount; ++i) {
    uint8_t m[32];
    if (pread(fd, m, sizeof m, moff + i * 32) != sizeof m) fatal("short read %s", host_path);
    CacheMapping cm{rd<uint64_t>(m), rd<uint64_t>(m + 8), rd<uint64_t>(m + 16),
                    rd<uint32_t>(m + 24), rd<uint32_t>(m + 28)};
    if (!vm::range_in_guest(cm.addr, cm.size)) fatal("cache mapping %#llx outside the guest", (unsigned long long)cm.addr);
    // __TPRO_CONST and __DATA_CONST start read-only; dyld makes them writable with
    // mprotect when it must. TPRO hardware is not there: dyld is told so (no
    // dyld_hw_tpro in apple[]).
    void* r = mmap(reinterpret_cast<void*>(cm.addr), cm.size, to_host_prot(cm.init_prot),
                   MAP_PRIVATE | MAP_FIXED, fd, static_cast<off_t>(cm.file_off));
    if (r == MAP_FAILED) fatal("map %s @%#llx: %s", host_path, (unsigned long long)cm.addr, strerror(errno));
    vm::mark(cm.addr, cm.size, true);
    if (first && (!g_cache.base || cm.addr < g_cache.base)) g_cache.base = cm.addr;
    if ((cm.addr & (vm::kPage - 1)) || (cm.size & (vm::kPage - 1))) {
      g_cache_overflow = true;
    } else if ((cm.max_prot & 2) || (cm.init_prot & 2)) {
      if (wr_file_idx < 0) {
        if (g_nwr_files < kMaxWrFiles) {
          wr_file_idx = g_nwr_files++;
          snprintf(g_wr_files[wr_file_idx], sizeof g_wr_files[0], "%s", host_path);
        } else {
          g_cache_overflow = true;
        }
      }
      if (wr_file_idx >= 0 && g_nwr_maps < kMaxWrMaps) {
        g_wr_maps[g_nwr_maps++] = {cm.addr, cm.size, cm.file_off, cm.init_prot, wr_file_idx};
      } else {
        g_cache_overflow = true;
      }
    } else {
      if (g_nro_ranges < kMaxRoRanges) {
        g_ro_ranges[g_nro_ranges++] = {cm.addr, cm.addr + vm::round_up(cm.size)};
      } else {
        g_cache_overflow = true;
      }
    }
    ILOG(kLoad, "cache %s: %#llx+%#llx prot %u", strrchr(host_path, '/') + 1,
         (unsigned long long)cm.addr, (unsigned long long)cm.size, cm.init_prot);
  }
  if (first) {
    memcpy(g_cache.uuid, hdr + 0x58, 16);
    // dyldInCacheMH / dyldInCacheEntry (dyld_cache_header offsets 0x78/0x80, dyld-1378)
    g_cache.dyld_mh = rd<uint64_t>(hdr + 0x78);
    g_cache.dyld_entry = rd<uint64_t>(hdr + 0x80);
    g_cache.size = rd<uint64_t>(hdr + 0xE8);  // sharedRegionSize
    g_cache.dynamic_offset = rd<uint64_t>(hdr + 0x1F0);
    g_cache.dynamic_size = rd<uint64_t>(hdr + 0x1F8);
    struct stat st;
    fstat(fd, &st);
    // As the guest's stat reports it: dyld compares the two.
    g_cache.dev = static_cast<uint32_t>(trap::volume_dev(host_path));
    g_cache.ino = st.st_ino;
  }
  close(fd);
}

// The cache's dynamic region: on iOS launchd's dyld builds it and the kernel copies it
// next to the cache. Layout (dyld-1378 DynamicRegion, v3): magic[16], FileIdTuple
// {fsid_t, fsobj_id_t}, u32 osCryptexPathOffset, u32 cachePathOffset, u64 pad,
// u128 systemWideFunctionVariantFlags, u128 processorFunctionVariantFlags; strings after.
void make_dynamic_region(const char* guest_dir) {
  if (!g_cache.dynamic_offset || !g_cache.dynamic_size) return;
  uint64_t addr = g_cache.base + g_cache.dynamic_offset;
  uint64_t len = vm::round_up(g_cache.dynamic_size);
  if (mmap(reinterpret_cast<void*>(addr), len, PROT_READ | PROT_WRITE,
           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED)
    fatal("dynamic region: %s", strerror(errno));
  vm::mark(addr, len, true);
  auto* p = reinterpret_cast<uint8_t*>(addr);
  memcpy(p, "dyld_data    v3", 16);
  uint32_t fsid[2] = {static_cast<uint32_t>(g_cache.dev), 0};
  uint32_t objid[2] = {static_cast<uint32_t>(g_cache.ino), static_cast<uint32_t>(g_cache.ino >> 32)};
  memcpy(p + 16, fsid, 8);
  memcpy(p + 24, objid, 8);
  // The OS cryptex's path is empty where the cache is on the System volume (watchOS).
  static const char kCryptex[] = "/System/Cryptexes/OS";
  bool cryptex = strncmp(guest_dir, kCryptex, sizeof kCryptex - 1) == 0;
  uint32_t cryptex_off = 80;
  memcpy(p + 32, &cryptex_off, 4);
  strcpy(reinterpret_cast<char*>(p + cryptex_off), cryptex ? kCryptex : "");
  uint32_t cache_off = 256;
  memcpy(p + 36, &cache_off, 4);
  strcpy(reinterpret_cast<char*>(p + cache_off), cache_guest_path());
  mprotect(p, len, PROT_READ);
  register_file(g_cache.dev, g_cache.ino, cache_guest_path());
}

// The same for a cache whose patches fwprep keeps a list of its own for (a watch's: the
// window server's two, and the face gallery left empty): fwprep wrote what its patches
// replaced into a file beside the cache when it prepared this firmware (restoreFile in
// tools/fwprep/cache.go: "uuid HEX", then "ADDRESS WORD" a line), and those words go back, in
// this process's copy of the pages. Nothing of the firmware is in ikernel for it. The file
// must be this cache's, by the UUID in the cache's header; a root without one (prepared
// before fwprep kept it) stays as it is, drawn on the CPU. Where the window server is kept
// from the GPU (--gpu-not backboardd: a GPU that draws for the apps alone), the words are
// those of fwprep's second file, which has all but the window server's (appsRestoreFile).
void restore_replaced_words(const char* host_dir) {
  char p[path::kMax];
  snprintf(p, sizeof p, "%s/%s", host_dir,
           gpu::kept_from("backboardd") ? "idroid-restore-apps" : "idroid-restore");
  int fd = open(p, O_RDONLY | O_CLOEXEC);
  if (fd < 0) {
    logf("ikernel: no %s: the window server stays on the CPU", p);
    return;
  }
  char text[4096];
  ssize_t n = read(fd, text, sizeof text - 1);
  close(fd);
  if (n <= 0) return;
  text[n] = 0;
  static const char kHex[] = "0123456789abcdef";
  char uuid[40] = "uuid ";
  for (int i = 0; i < 16; i++) {
    uuid[5 + 2 * i] = kHex[g_cache.uuid[i] >> 4];
    uuid[6 + 2 * i] = kHex[g_cache.uuid[i] & 15];
  }
  uuid[37] = '\n';
  uuid[38] = 0;
  if (strncmp(text, uuid, 38) != 0) {
    logf("ikernel: %s is another cache's: the window server stays on the CPU", p);
    return;
  }
  struct Word { uint64_t addr; uint32_t word; };
  Word words[64];
  int count = 0;
  for (char* line = text + 38; *line && count < 64;) {
    char* end;
    uint64_t addr = strtoull(line, &end, 16);
    if (end == line || *end != ' ') break;
    char* word = end + 1;
    uint64_t w = strtoull(word, &end, 16);
    if (end == word || (*end != '\n' && *end != 0) || w > 0xFFFFFFFFull) break;
    if (!vm::range_in_guest(addr, 4) || (addr & 3)) {
      logf("ikernel: %s names %#llx, which is not the cache's code: nothing restored", p,
           (unsigned long long)addr);
      return;
    }
    words[count++] = {addr, static_cast<uint32_t>(w)};
    line = *end ? end + 1 : end;
  }
  for (int i = 0; i < count; i++)
    if (*reinterpret_cast<uint32_t*>(words[i].addr) != words[i].word &&
        !vm::write_code(words[i].addr, &words[i].word, 4))
      fatal("cache code at %#llx: %s", (unsigned long long)words[i].addr, strerror(errno));
  logf("ikernel: %d words of the cache restored for the GPU (%s)", count, p);
}

constexpr uint32_t kSvcInsn = 0xD4001001u;           // svc #0x80
constexpr uint32_t kMrsTpidrMask = 0xFFFFFFE0u;
constexpr uint32_t kMrsTpidrEl0 = 0xD53BD040u;       // mrs xN, tpidr_el0
constexpr uint32_t kMovFromXzr = 0xAA1F03E0u;        // mov xN, xzr

bool encode_b(uint64_t from, uint64_t to, uint32_t* out) {
  int64_t delta = static_cast<int64_t>(to - from);
  if ((delta & 3) != 0) return false;
  int64_t rel = delta >> 2;
  if (rel < -(1LL << 25) || rel >= (1LL << 25)) return false;
  *out = 0x14000000u | (static_cast<uint32_t>(rel) & 0x03FFFFFFu);
  return true;
}

bool is_safe_svc_next(uint32_t next) {
  return next == 0xD65F03C0u ||                      // ret
         next == 0xD65F0FFFu ||                      // retab
         next == 0xD65F0BFFu ||                      // retaa
         (next & 0xFF00001Fu) == 0x54000003u ||      // b.lo
         (next & 0xFF00001Fu) == 0x54000002u;        // b.hs
}

// Finds a free guest range of `len` bytes in the shared region within ARM64 `b` range
// (±127 MiB) of every address in [lo, hi).
uint64_t alloc_trampoline_near(uint64_t lo, uint64_t hi, uint64_t len) {
  constexpr uint64_t kMaxSpan = 0x07f00000ull;  // 127 MiB (< 128 MiB B limit)
  uint64_t up_start = vm::round_up(hi);
  uint64_t up_end = lo + kMaxSpan;
  if (up_start < vm::kSharedRegionBase) up_start = vm::kSharedRegionBase;
  // Pack the first images into the gap below them first. The next gap
  // is the only one within branch range of much of SwiftUICore on J510.
  uint64_t dn_end = hi > kMaxSpan ? hi - kMaxSpan : vm::kSharedRegionBase;
  if (dn_end < vm::kSharedRegionBase) dn_end = vm::kSharedRegionBase;
  uint64_t dn_start = vm::round_down(lo);
  if (dn_start >= len + dn_end) {
    for (uint64_t a = dn_start - len; a >= dn_end; a -= vm::kPage) {
      if (vm::is_free(a, len)) return a;
      if (a < dn_end + vm::kPage) break;
    }
  }
  for (uint64_t a = up_start; a + len <= up_end && a + len <= vm::kNestingStart; a += vm::kPage) {
    if (vm::is_free(a, len)) return a;
  }
  return 0;
}

// Builds a userspace fast-svc trampoline page at `tramp` (size `tramp_len`) for `sites`.
// Layout:
//   +0x00..+0x17: shared 6-insn dispatcher (saves x15, loads pc_table[i] into fast_uc.pc, br host)
//   +0x18..+0x1F: .quad &idroid_fast_svc_entry
//   +0x20..      : N * 16-byte per-site thunks (mrs x17,tpidr_el0; str x16,[x17,#72]; movz x16,#i; b +0)
//   +pc_table_off: N * 8-byte return PCs (sites[i] + 4)
bool emit_svc_trampoline(uint64_t tramp, uint64_t tramp_len, const std::vector<uint64_t>& sites) {
  if (sites.empty() || sites.size() > 65535) return false;
  uint64_t pc_table_off = 0x20 + sites.size() * 16;
  uint64_t need = pc_table_off + sites.size() * 8;
  if (need > tramp_len || pc_table_off - 4 >= (1ull << 20)) return false;

  void* mem = mmap(reinterpret_cast<void*>(tramp), tramp_len, PROT_READ | PROT_WRITE,
                   MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  if (mem == MAP_FAILED) return false;

  auto* w = reinterpret_cast<uint32_t*>(tramp);
  constexpr uint32_t kOffTmp15 = static_cast<uint32_t>(__builtin_offsetof(ThreadHost, tmp_x15));
  constexpr uint32_t kOffTmp16 = static_cast<uint32_t>(__builtin_offsetof(ThreadHost, tmp_x16));
  constexpr uint32_t kOffFastPc = static_cast<uint32_t>(__builtin_offsetof(ThreadHost, fast_uc) +
                                                        __builtin_offsetof(ucontext_t, uc_mcontext) +
                                                        __builtin_offsetof(mcontext_t, pc));
  uint32_t imm_adr = static_cast<uint32_t>(pc_table_off - 4);
  w[0] = 0xF9000000u | ((kOffTmp15 / 8) << 10) | (17u << 5) | 15u;  // str x15, [x17, #TH_TMP15]
  w[1] = 0x10000000u | ((imm_adr & 3u) << 29) | (((imm_adr >> 2) & 0x7FFFFu) << 5) | 15u;  // adr x15, pc_table
  w[2] = 0xF87079F0u;  // ldr x16, [x15, x16, lsl #3]
  w[3] = 0xF9000000u | ((kOffFastPc / 8) << 10) | (17u << 5) | 16u;  // str x16, [x17, #TH_FAST_PC]
  w[4] = 0x58000000u | (2u << 5) | 16u;  // ldr x16, [pc, #8] (+0x18)
  w[5] = 0xD61F0200u;  // br x16
  uint64_t host_entry = reinterpret_cast<uint64_t>(&idroid_fast_svc_entry);
  memcpy(reinterpret_cast<void*>(tramp + 0x18), &host_entry, 8);

  for (size_t i = 0; i < sites.size(); ++i) {
    uint64_t t_addr = tramp + 0x20 + i * 16;
    uint32_t* tw = reinterpret_cast<uint32_t*>(t_addr);
    tw[0] = kMrsTpidrEl0 | 17u;  // mrs x17, tpidr_el0
    tw[1] = 0xF9000000u | ((kOffTmp16 / 8) << 10) | (17u << 5) | 16u;  // str x16, [x17, #TH_TMP16]
    tw[2] = 0xD2800000u | (static_cast<uint32_t>(i) << 5) | 16u;  // movz x16, #i
    if (!encode_b(t_addr + 12, tramp, &tw[3])) {
      munmap(mem, tramp_len);
      return false;
    }
    uint64_t ret_pc = sites[i] + 4;
    memcpy(reinterpret_cast<void*>(tramp + pc_table_off + i * 8), &ret_pc, 8);
  }

  __builtin___clear_cache(reinterpret_cast<char*>(tramp), reinterpret_cast<char*>(tramp + tramp_len));
  if (mprotect(mem, tramp_len, PROT_READ | PROT_EXEC) != 0) {
    munmap(mem, tramp_len);
    return false;
  }
  vm::mark(tramp, tramp_len, true);
  return true;
}

void patch_pages_words(std::vector<std::pair<uint64_t, uint32_t>>& patches) {
  if (patches.empty()) return;
  std::sort(patches.begin(), patches.end());
  uint8_t page_buf[vm::kPage];
  for (size_t i = 0; i < patches.size();) {
    uint64_t page = vm::round_down(patches[i].first);
    memcpy(page_buf, reinterpret_cast<const void*>(page), vm::kPage);
    size_t j = i;
    while (j < patches.size() && vm::round_down(patches[j].first) == page) {
      uint64_t off = patches[j].first - page;
      memcpy(page_buf + off, &patches[j].second, 4);
      ++j;
    }
    if (!vm::write_code(page, page_buf, vm::kPage))
      fatal("fast-svc patch page %#llx: %s", (unsigned long long)page, strerror(errno));
    i = j;
  }
}

bool encode_cssc_unary(uint64_t site, uint64_t stub, uint32_t* words);
constexpr size_t kUnaryStride = 5 * sizeof(uint32_t);

enum class StubOwner { SharedCache, Executable };

template<class Emit>
void emit_arithmetic_stubs(const std::vector<uint64_t>& sites, uint64_t stride,
                           const char* description,
                           std::vector<std::pair<uint64_t, uint32_t>>& patches, Emit emit,
                           std::vector<uint64_t>* unary = nullptr,
                           StubOwner owner = StubOwner::SharedCache) {
  const bool shared = owner == StubOwner::SharedCache;
  // The dynamic region is recorded last. Filling its slot with an optional
  // stub forces every child to rebuild the entire cache on exec.
  if (sites.empty() || (shared && g_nro_ranges >= kMaxRoRanges - 1)) return;
  uint64_t len = vm::round_up(sites.size() * stride);
  // The executable is mapped after the shared cache. Its private stubs
  // must be discarded on exec rather than inherited as cache pages.
  uint64_t start = shared ? alloc_trampoline_near(sites.front(), sites.back() + 4, len)
                          : vm::allocate(len, sites.back());
  if (!start) return;
  void* mapping = mmap(reinterpret_cast<void*>(start), len, PROT_READ | PROT_WRITE,
                       MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
  if (mapping == MAP_FAILED) {
    if (!shared) vm::mark(start, len, false);
    return;
  }

  std::vector<std::pair<uint64_t, uint32_t>> branches;
  for (size_t i = 0; i < sites.size(); ++i) {
    const uint64_t site = sites[i], stub = start + i * stride;
    auto* words = reinterpret_cast<uint32_t*>(stub);
    uint32_t branch;
    if (!encode_b(site, stub, &branch) || !emit(site, stub, words)) continue;
    branches.emplace_back(site, branch);
  }

  // Small ABS and CTZ stubs can use the tail of this image's last 16 KiB
  // page. Allocating a separate page per image exhausts the reachable gaps
  // before ImageIO's inner loops. Keep the unplaced prefix for the later pass.
  const size_t primary = branches.size();
  if (unary) {
    size_t remaining = unary->size();
    for (uint64_t stub = start + sites.size() * stride;
         remaining && stub + kUnaryStride <= start + len; stub += kUnaryStride) {
      const uint64_t site = (*unary)[remaining - 1];
      uint32_t branch;
      if (!encode_b(site, stub, &branch) ||
          !encode_cssc_unary(site, stub, reinterpret_cast<uint32_t*>(stub))) break;
      branches.emplace_back(site, branch);
      --remaining;
    }
  }

  __builtin___clear_cache(reinterpret_cast<char*>(start), reinterpret_cast<char*>(start + len));
  if (branches.empty() || mprotect(mapping, len, PROT_READ | PROT_EXEC) != 0) {
    munmap(mapping, len);
    if (!shared) vm::mark(start, len, false);
    return;
  }
  if (shared) {
    vm::mark(start, len, true);
    g_ro_ranges[g_nro_ranges++] = {start, start + len};
  }
  patches.insert(patches.end(), branches.begin(), branches.end());
  logf("ikernel: lowered %zu %s", primary, description);
  // Failed mappings must leave every site eligible for the fallback pass.
  if (unary && branches.size() > primary) {
    const size_t packed = branches.size() - primary;
    unary->resize(unary->size() - packed);
    logf("ikernel: lowered %zu CSSC CTZ/ABS instructions in page tails", packed);
  }
}

// Swift array indexing on J510 uses MADDPT/MSUBPT. Two sign-extended
// 32-bit operands always have a representable signed 64-bit product.
// Keep all other cases on the generic emulator, including tag changes,
// prior poison, and aliases. The fast path changes only Rd, never NZCV.
constexpr size_t kMultiplyWords = 18;
bool encode_pointer_multiply(uint64_t site, uint64_t stub, uint32_t* words) {
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  const uint32_t ra = (insn >> 10) & 31, rm = (insn >> 16) & 31;
  if (rd == 31 || rd == rn || rd == rm || rd == ra) return false;
  // ASR #31 must give zero or minus one. Add one and discard bit zero.
  auto check_width = [&](uint32_t i, uint32_t src) {
    words[i] = 0x935ffc00u | (src << 5) | rd;
    words[i + 1] = 0x91000400u | (rd << 5) | rd;
    words[i + 2] = 0xd341fc00u | (rd << 5) | rd;
    words[i + 3] = 0xb5000000u | ((16 - i - 3) << 5) | rd;
  };
  check_width(0, rn);
  check_width(4, rm);
  words[8] = 0xca400400u | (ra << 16) | (ra << 5) | rd;
  words[9] = 0xb7b00000u | (7u << 5) | rd;
  words[10] = insn & ~0x00600000u;  // madd/msub
  words[11] = 0xca000000u | (ra << 16) | (rd << 5) | rd;
  words[12] = 0xd378fc00u | (rd << 5) | rd;  // lsr #56
  words[13] = 0xb5000000u | (3u << 5) | rd;
  words[14] = words[10];
  words[16] = insn;
  return encode_b(stub + 15 * 4, site + 4, &words[15]) &&
         encode_b(stub + 17 * 4, site + 4, &words[17]);
}

// CTZ and ABS are frequent in dictionary lookups and image decoding on J510.
// Only the destination changes, including when it aliases the input. The
// branch for ABS tests the original sign bit without modifying NZCV.
bool encode_cssc_unary(uint64_t site, uint64_t stub, uint32_t* words) {
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t sf = insn & 0x80000000u;
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  switch (insn & 0x7ffffc00u) {
    case 0x5ac01800u:  // CTZ = CLZ(RBIT(x)), including the all-zero case.
      words[0] = sf | 0x5ac00000u | (rn << 5) | rd;
      words[1] = sf | 0x5ac01000u | (rd << 5) | rd;
      return encode_b(stub + 8, site + 4, &words[2]);
    case 0x5ac02000u:  // ABS: negate only negative values, wrapping INT_MIN.
      words[0] = sf | 0x36f80000u | (3u << 5) | rn;  // tbz rn, #31/#63, +12
      words[1] = sf | 0x4b0003e0u | (rn << 16) | rd;
      words[3] = sf | 0x2a0003e0u | (rn << 16) | rd;
      return encode_b(stub + 8, site + 4, &words[2]) &&
             encode_b(stub + 16, site + 4, &words[4]);
    default:
      return false;
  }
}

bool encode_cnt32(uint64_t site, uint64_t stub, uint32_t* words) {
  return emit_cnt32(*reinterpret_cast<const uint32_t*>(site), words) &&
         encode_b(stub + kCnt32Words * 4, site + 4, &words[kCnt32Words]);
}

// CSSC min/max leaves NZCV intact. When both operands have the same sign,
// subtraction cannot overflow and its sign gives their order. If the result
// overwrites an input, recover that input from the difference and the other one.
bool encode_cssc_minmax(uint64_t site, uint64_t stub, uint32_t* words) {
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t sf = insn & 0x80000000u;
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31, rm = (insn >> 16) & 31;
  const bool is_unsigned = insn & 0x400;
  const bool minimum = insn & 0x800;
  auto move = [=](uint32_t source) { return sf | 0x2a0003e0u | (source << 16) | rd; };
  if (rn == rm) {
    words[0] = move(rn);
    return encode_b(stub + 4, site + 4, &words[1]);
  }
  auto recover = [=](uint32_t source) {
    if (source != rd) return move(source);
    if (rd == rn) return sf | 0x0b000000u | (rm << 16) | (rd << 5) | rd;  // difference + right
    return sf | 0x4b000000u | (rd << 16) | (rn << 5) | rd;  // left - difference
  };
  auto branch_on_sign = [=](uint32_t reg, uint32_t distance, bool negative) {
    return sf | (negative ? 0x37f80000u : 0x36f80000u) | (distance << 5) | reg;
  };
  constexpr uint32_t kLeftSmaller = 10, kLeftLarger = 12;
  if (!encode_b(stub + 7 * 4, site + 4, &words[7]) ||
      !encode_b(stub + 9 * 4, site + 4, &words[9]) ||
      !encode_b(stub + 11 * 4, site + 4, &words[11]) ||
      !encode_b(stub + 13 * 4, site + 4, &words[13])) return false;
  words[0] = branch_on_sign(rn, 3, false);
  words[1] = branch_on_sign(rm, 3, true);  // both negative: compare their difference
  words[2] = 0x14000000u | ((is_unsigned ? kLeftLarger : kLeftSmaller) - 2);
  words[3] = branch_on_sign(rm, (is_unsigned ? kLeftSmaller : kLeftLarger) - 3, true);
  words[4] = sf | 0x4b000000u | (rm << 16) | (rn << 5) | rd;  // both nonnegative or both negative
  words[5] = branch_on_sign(rd, 3, true);
  words[6] = recover(minimum ? rm : rn);
  words[8] = recover(minimum ? rn : rm);
  words[kLeftSmaller] = move(minimum ? rn : rm);
  words[kLeftLarger] = move(minimum ? rm : rn);
  return true;
}

bool encode_cssc_minmax_imm(uint64_t site, uint64_t stub, uint32_t* words) {
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t sf = insn & 0x80000000u;
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  const bool is_unsigned = insn & (1u << 18);
  const bool minimum = insn & (1u << 19);
  const uint32_t byte = (insn >> 10) & 255;
  const bool negative = !is_unsigned && byte >= 128;
  const uint32_t move_constant = sf | (negative ? 0x12800000u | ((255u - byte) << 5)
                                              : 0x52800000u | (byte << 5)) | rd;
  const uint32_t move_source = sf | 0x2a0003e0u | (rn << 16) | rd;
  if (rn == 31) {
    words[0] = negative == minimum ? move_constant : move_source;
    return encode_b(stub + 4, site + 4, &words[1]);
  }
  auto addsub_imm = [=](uint32_t source, bool add) {
    const uint32_t magnitude = negative ? 256 - byte : byte;
    return sf | (add ? 0x11000000u : 0x51000000u) | (magnitude << 10) | (source << 5) | rd;
  };
  const uint32_t recover_source = rd == rn ? addsub_imm(rd, !negative) : move_source;
  constexpr uint32_t kLeftLarger = 7, kLeftSmaller = 9;
  if (!encode_b(stub + 4 * 4, site + 4, &words[4]) ||
      !encode_b(stub + 6 * 4, site + 4, &words[6]) ||
      !encode_b(stub + 8 * 4, site + 4, &words[8]) ||
      !encode_b(stub + 10 * 4, site + 4, &words[10])) return false;
  // Different signs can be decided before overwriting either operand.
  const uint32_t different = negative || is_unsigned ? kLeftLarger : kLeftSmaller;
  words[0] = sf | (negative ? 0x36f80000u : 0x37f80000u) | (different << 5) | rn;
  words[1] = addsub_imm(rn, negative);  // left - immediate
  words[2] = sf | 0x37f80000u | (3u << 5) | rd;
  words[3] = minimum ? move_constant : recover_source;
  words[5] = minimum ? recover_source : move_constant;
  words[kLeftLarger] = minimum ? move_constant : move_source;
  words[kLeftSmaller] = minimum ? move_source : move_constant;
  return true;
}

// ADDPT/SUBPT trap on hosts without checked pointer arithmetic. With matching
// sign and poison bits in the base, and the same tag in the result, ordinary
// add/subtract gives the same answer. Other cases use the original instruction.
// The destination is the only scratch register and must differ from both inputs.
uint32_t ordinary_pointer_addsub(uint32_t insn) {
  return ((insn & 0x40000000u) ? 0xcb000000u : 0x8b000000u) | (insn & 0x001f1fffu);
}

bool encode_checked_pointer_addsub(uint64_t site, uint64_t stub, uint32_t* words) {
  if (!encode_b(stub + 7 * 4, site + 4, &words[7]) ||
      !encode_b(stub + 9 * 4, site + 4, &words[9])) return false;
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  const uint32_t ordinary = ordinary_pointer_addsub(insn);
  words[0] = 0xca400400u | (rn << 16) | (rn << 5) | rd;  // eor rd, rn, rn, lsr #1
  words[1] = 0xb7b00000u | (7u << 5) | rd;              // tbnz rd, #54, word 8
  words[2] = ordinary;
  words[3] = 0xca000000u | (rn << 16) | (rd << 5) | rd;  // compare tags
  words[4] = 0xd340fc00u | (56u << 16) | (rd << 5) | rd;
  words[5] = 0xb5000000u | (3u << 5) | rd;  // cbnz rd, word 8
  words[6] = ordinary;
  words[8] = insn;
  return true;
}

// Objective-C looks up tagged values on every frame. A tag mismatch
// there is common enough that even the slow path needs to stay native.
// In the exceptional case keep result[53:0], restore base[63:55], and
// set bit 54 to the inverse of bit 55, exactly as checked_pointer does.
// Only Rd is written. No instruction changes NZCV.
bool encode_objc_pointer_addsub(uint64_t site, uint64_t stub, uint32_t* words) {
  if (!encode_checked_pointer_addsub(site, stub, words) ||
      !encode_b(stub + 14 * 4, site + 4, &words[14]) ||
      !encode_b(stub + 16 * 4, site + 4, &words[16])) return false;
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  const uint32_t same = (rd << 5) | rd;
  words[8] = ordinary_pointer_addsub(insn);
  words[9] = 0xca000000u | (rn << 16) | same;  // eor rd, rd, rn
  words[10] = 0x9240d400u | same;               // and rd, rd, #(2^54 - 1)
  words[11] = words[9];
  words[12] = 0xb7b80060u | rn;                // tbnz rn, #55, word 15
  words[13] = 0xb24a0000u | same;              // orr rd, rd, #(1 << 54)
  words[15] = 0x9249f800u | same;              // bic rd, rd, #(1 << 54)
  return true;
}

void emit_checked_pointer_addsub(const std::vector<uint64_t>& sites, const char* image,
                                 std::vector<std::pair<uint64_t, uint32_t>>& patches) {
  const size_t before = patches.size();
  const bool objc = std::string_view(image) == "/usr/lib/libobjc.A.dylib";
  emit_arithmetic_stubs(sites, (objc ? 17 : 10) * sizeof(uint32_t), "checked pointer add/subtract instructions",
                        patches, objc ? encode_objc_pointer_addsub : encode_checked_pointer_addsub);
  if (patches.size() > before) ILOG(kLoad, "checked pointer add/subtract: %zu sites in %s",
                                   patches.size() - before, image);
}

// When the destination overlaps one input, test the tag without borrowing a
// register or modifying flags. On overflow, undo the ordinary operation before
// running the original one. A shifted offset must be recoverable if overwritten.
constexpr size_t kCheckedInPlaceWords = 31;
bool emit_checked_pointer_in_place(uint64_t site, uint64_t stub, uint32_t* words) {
  const uint32_t insn = *reinterpret_cast<const uint32_t*>(site);
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  const bool writes_offset = rd != rn;
  const uint32_t shift = writes_offset ? (insn >> 10) & 7 : 0;
  const size_t resume = 19 + shift, fallback = resume + 1;
  const size_t original = fallback + (shift ? 2 : 1);
  if (!encode_b(stub + resume * 4, site + 4, &words[resume]) ||
      !encode_b(stub + (original + 1) * 4, site + 4, &words[original + 1])) return false;

  auto check_bit = [](uint32_t reg, uint32_t bit, size_t delta) {
    return 0x37000000u | ((bit & 32u) << 26) | ((bit & 31u) << 19) |
           (static_cast<uint32_t>(delta) << 5) | reg;
  };
  for (size_t i = 0; i < 10; ++i) words[i] = check_bit(rn, 54u + i, original - i);
  for (size_t i = 0; i < shift; ++i)
    words[10 + i] = check_bit(rd, 64u - shift + i, original - (10 + i));
  const uint32_t ordinary = ordinary_pointer_addsub(insn);
  words[10 + shift] = ordinary;
  for (size_t i = 0; i < 8; ++i)
    words[11 + shift + i] = check_bit(rd, 56u + i, fallback - (11 + shift + i));

  const bool subtract = insn & 0x40000000u;
  if (writes_offset) {
    // ADD is undone by result - base, SUB by base - result.
    const uint32_t minuend = subtract ? rn : rd, subtrahend = subtract ? rd : rn;
    words[fallback] = 0xcb000000u | (subtrahend << 16) | (minuend << 5) | rd;
    if (shift) words[fallback + 1] = 0xd340fc00u | (shift << 16) | (rd << 5) | rd;  // lsr
  } else {
    words[fallback] = ordinary ^ 0x40000000u;
  }
  words[original] = insn;
  return true;
}

// Rewrites access to the guest's thread pointer and redirects supported SVC sites.
// Hot arithmetic in indexing, rendering and app startup gets native sequences when needed.
void patch_shared_cache_instructions() {
  const uint64_t base = g_cache.base;
  if (!base) return;
  uint32_t images[2];  // imagesOffset, imagesCount
  memcpy(images, reinterpret_cast<const void*>(base + 0x1c0), sizeof images);
  if (images[1] > 20000) return;

  std::vector<std::pair<uint64_t, uint32_t>> word_patches;
  std::vector<std::vector<uint64_t>> pending_unary;
  std::vector<std::vector<uint64_t>> pending_media;
  size_t total_svc = 0, total_tpidr = 0;
  const bool native_cssc = getauxval(AT_HWCAP2) & HWCAP2_CSSC;

  for (uint32_t idx = 0; idx < images[1]; ++idx) {
    struct { uint64_t address, mod_time, inode; uint32_t path_offset, pad; } info;
    memcpy(&info, reinterpret_cast<const void*>(base + images[0] + idx * sizeof info), sizeof info);
    const char* name = reinterpret_cast<const char*>(base + info.path_offset);
    bool do_svc = (strcmp(name, "/usr/lib/system/libsystem_kernel.dylib") == 0 ||
                   strcmp(name, "/usr/lib/dyld") == 0);
    bool do_tpidr = do_svc ||
                    strcmp(name, "/usr/lib/system/libsystem_malloc.dylib") == 0 ||
                    strcmp(name, "/usr/lib/system/libdispatch.dylib") == 0 ||
                    strcmp(name, "/usr/lib/system/libsystem_pthread.dylib") == 0;
    // Sampled in the launch database, app startup, icon and widget renderers.
    constexpr std::string_view kCsscImages[] = {
        "/System/Library/PrivateFrameworks/AttributeGraph.framework/AttributeGraph",
        "/System/Library/Frameworks/IOKit.framework/Versions/A/IOKit",
        "/usr/lib/swift/libswiftSystem.dylib",
        "/usr/lib/libcompression.dylib",
        "/usr/lib/system/libsystem_pthread.dylib",
        "/System/Library/PrivateFrameworks/GRDBv7Internal.framework/GRDBv7Internal",
        "/System/Library/Frameworks/Accelerate.framework/Frameworks/vImage.framework/vImage",
        "/System/Library/Frameworks/CoreText.framework/CoreText",
        "/System/Library/PrivateFrameworks/FontServices.framework/libFontParser.dylib",
        "/usr/lib/libz.1.dylib",
        "/System/Library/PrivateFrameworks/Gestures.framework/Gestures",
        "/System/Library/PrivateFrameworks/SpringBoardHome.framework/SpringBoardHome",
        "/System/Library/Frameworks/SwiftUICore.framework/SwiftUICore",
        "/System/Library/Frameworks/ExtensionFoundation.framework/ExtensionFoundation",
        "/System/Library/PrivateFrameworks/AccessibilityUtilities.framework/AccessibilityUtilities",
        "/System/Library/PrivateFrameworks/UIKitCore.framework/UIKitCore",
        "/usr/lib/libsqlite3.dylib",
        "/usr/lib/libate.dylib",
        "/System/Library/PrivateFrameworks/CoreServicesStore.framework/CoreServicesStore",
        "/System/Library/Frameworks/Foundation.framework/Foundation",
        "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation",
        "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics",
        "/System/Library/Frameworks/CoreImage.framework/CoreImage",
        "/System/Library/Frameworks/ImageIO.framework/ImageIO",
        "/System/Library/Frameworks/Metal.framework/Metal",
        "/System/Library/Frameworks/QuartzCore.framework/QuartzCore",
        "/System/Library/PrivateFrameworks/AppleMediaServicesKitInternal.framework/AppleMediaServicesKitInternal",
        "/System/Library/PrivateFrameworks/CoreAutoLayout.framework/CoreAutoLayout",
        "/System/Library/PrivateFrameworks/CoreNLP.framework/CoreNLP",
        "/System/Library/PrivateFrameworks/CoreSVG.framework/CoreSVG",
        "/usr/lib/dyld",
        "/usr/lib/libc++.1.dylib",
        "/usr/lib/libc++abi.dylib",
        "/usr/lib/libicucore.A.dylib",
        "/usr/lib/swift/libswiftCore.dylib",
        "/usr/lib/system/libsystem_c.dylib",
        "/usr/lib/system/libsystem_featureflags.dylib",
        "/usr/lib/system/libdispatch.dylib",
        "/usr/lib/system/libsystem_malloc.dylib",
        "/System/Library/PrivateFrameworks/ChronoServices.framework/ChronoServices",
    };
    const std::string_view image(name);
    const bool swift = image == "/usr/lib/swift/libswiftCore.dylib";
    // Decoding the bundled 3D and video previews can keep several CPUs
    // delivering unsupported-instruction signals long after returning Home.
    // Share the same checked arithmetic and CSSC translations as UIKit.
    constexpr std::string_view kMediaImages[] = {
        // The audio mixer loads these models during startup.
        "/System/Library/PrivateFrameworks/MIL.framework/MIL",
        "/System/Library/Frameworks/Accelerate.framework/Frameworks/vecLib.framework/libBNNS.dylib",
        "/System/Library/Frameworks/VideoToolbox.framework/VideoToolbox",
        // The Mini H.264 decoder traps on checked pointer arithmetic for every
        // macroblock. When it falls behind, only the next keyframe catches up.
        "/System/Library/VideoCodecs/H264SW.videocodec",
        "/System/Library/Frameworks/CoreMedia.framework/CoreMedia",
        "/System/Library/PrivateFrameworks/AppleJPEG.framework/AppleJPEG",
        "/System/Library/PrivateFrameworks/CoreRE.framework/CoreRE",
        "/System/Library/PrivateFrameworks/CoreRealityIO.framework/CoreRealityIO",
        "/System/Library/PrivateFrameworks/RealityIO.framework/RealityIO",
        "/usr/lib/libAppleEXR.dylib",
        "/usr/lib/usd/libusd_ms.dylib",
    };
    const bool media = std::ranges::find(kMediaImages, image) != std::end(kMediaImages);
    const bool do_cssc = !native_cssc &&
        (media || std::ranges::find(kCsscImages, image) != std::end(kCsscImages));
    // Checked arithmetic in the same startup and rendering paths, including
    // the Objective-C dispatch libraries used on newer firmware. Keep
    // libcorecrypto's code intact for its power-on integrity test.
    constexpr std::string_view kCheckedPointerImages[] = {
        "/System/Library/PrivateFrameworks/ProtocolBuffer.framework/ProtocolBuffer",
        "/usr/lib/swift/libswiftSystem.dylib",
        "/System/Library/PrivateFrameworks/IconServices.framework/IconServices",
        "/usr/lib/libcompression.dylib",
        "/System/Library/Frameworks/CoreServices.framework/CoreServices",
        "/System/Library/PrivateFrameworks/ChronoKit.framework/ChronoKit",
        "/System/Library/PrivateFrameworks/ShellSceneKit.framework/ShellSceneKit",
        "/System/Library/PrivateFrameworks/UIFoundation.framework/UIFoundation",
        "/System/Library/PrivateFrameworks/BaseBoard.framework/BaseBoard",
        "/System/Library/PrivateFrameworks/BackBoardHIDTouchEventProcessor.framework/BackBoardHIDTouchEventProcessor",
        "/usr/lib/libate.dylib",
        "/usr/lib/libobjc.A.dylib",
        "/usr/lib/dyld",
        "/usr/lib/libc++.1.dylib",
        "/usr/lib/libc++abi.dylib",
        "/usr/lib/libicucore.A.dylib",
        "/usr/lib/liblangid.dylib",
        "/usr/lib/libsqlite3.dylib",
        "/usr/lib/libz.1.dylib",
        "/usr/lib/swift/libswiftCore.dylib",
        "/usr/lib/system/libdispatch.dylib",
        "/usr/lib/system/libsystem_c.dylib",
        "/usr/lib/system/libsystem_featureflags.dylib",
        // Mini startup repeatedly walks the group database in si_grouplist.
        "/usr/lib/system/libsystem_info.dylib",
        "/usr/lib/system/libsystem_collections.dylib",
        "/usr/lib/system/libsystem_malloc.dylib",
        "/usr/lib/system/libsystem_platform.dylib",
        "/usr/lib/system/libsystem_trace.dylib",
        "/usr/lib/system/libxpc.dylib",
        "/System/Library/Frameworks/Accelerate.framework/Frameworks/vImage.framework/vImage",
        "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation",
        "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics",
        "/System/Library/Frameworks/CoreImage.framework/CoreImage",
        "/System/Library/Frameworks/CoreText.framework/CoreText",
        "/System/Library/Frameworks/ExtensionFoundation.framework/ExtensionFoundation",
        "/System/Library/Frameworks/WidgetKit.framework/WidgetKit",
        "/System/Library/PrivateFrameworks/ChronoServices.framework/ChronoServices",
        "/System/Library/PrivateFrameworks/SpringBoardHome.framework/SpringBoardHome",
        "/System/Library/Frameworks/Foundation.framework/Foundation",
        "/System/Library/Frameworks/ImageIO.framework/ImageIO",
        "/System/Library/Frameworks/QuartzCore.framework/QuartzCore",
        "/System/Library/Frameworks/SwiftUICore.framework/SwiftUICore",
        "/System/Library/PrivateFrameworks/AnimationKit.framework/AnimationKit",
        "/System/Library/PrivateFrameworks/AppleMediaServicesKitInternal.framework/AppleMediaServicesKitInternal",
        "/System/Library/PrivateFrameworks/AttributeGraph.framework/AttributeGraph",
        "/System/Library/PrivateFrameworks/CoreAutoLayout.framework/CoreAutoLayout",
        "/System/Library/PrivateFrameworks/CoreServicesInternal.framework/CoreServicesInternal",
        "/System/Library/PrivateFrameworks/CoreServicesStore.framework/CoreServicesStore",
        "/System/Library/PrivateFrameworks/CoreUI.framework/CoreUI",
        "/System/Library/PrivateFrameworks/FontServices.framework/libFontParser.dylib",
        "/System/Library/PrivateFrameworks/Gestures.framework/Gestures",
        "/System/Library/PrivateFrameworks/HIDAnalytics.framework/HIDAnalytics",
        "/System/Library/PrivateFrameworks/RenderBox.framework/RenderBox",
        "/System/Library/PrivateFrameworks/UIKitCore.framework/UIKitCore",
    };
    // The cache has separate implementations for different message-send signatures.
    constexpr std::string_view kMsgSend = "/usr/lib/objc/libobjcMsgSend";
    constexpr std::string_view kDylib = ".dylib";
    const bool objc_msg_send = image.size() >= kMsgSend.size() + kDylib.size() &&
        image.starts_with(kMsgSend) && image.ends_with(kDylib) &&
        image.substr(kMsgSend.size(), image.size() - kMsgSend.size() - kDylib.size())
             .find_first_not_of("0123456789") == std::string_view::npos;
    const bool do_checked_addsub = media || objc_msg_send ||
        std::ranges::find(kCheckedPointerImages, image) != std::end(kCheckedPointerImages);
    const bool camera = image == "/System/Library/PrivateFrameworks/CMCapture.framework/CMCapture" &&
                        !identity::watch();
    if (!do_svc && !do_tpidr && !do_cssc && !do_checked_addsub && !camera) continue;

    uint32_t mh[8];
    memcpy(mh, reinterpret_cast<const void*>(info.address), sizeof mh);
    if (mh[0] != 0xFEEDFACF || mh[5] > (1u << 20)) continue;
    const uint8_t* cmds = reinterpret_cast<const uint8_t*>(info.address + 32);

    std::vector<uint64_t> svc_sites;
    std::vector<uint64_t> cssc_sites, cssc_unary_sites, swift_multiply;
    std::vector<uint64_t> cssc_imm_sites, cnt32_sites;
    std::vector<uint64_t> checked_addsub_sites;
    std::vector<uint64_t> checked_in_place_sites;
    for (uint32_t at = 0, k = 0; k < mh[4] && at + 8 <= mh[5]; ++k) {
      uint32_t cmd = rd<uint32_t>(cmds + at), len = rd<uint32_t>(cmds + at + 4);
      if (len < 8 || len > mh[5] - at) break;
      if (cmd == 0x19 && len >= 72) {  // LC_SEGMENT_64
        uint32_t initprot = rd<uint32_t>(cmds + at + 60);
        uint32_t nsects = rd<uint32_t>(cmds + at + 64);
        if (initprot & 4) {
          for (uint32_t s = 0; s < nsects && 72 + (s + 1) * 80ull <= len; ++s) {
            const uint8_t* sect = cmds + at + 72 + s * 80;
            uint64_t saddr = rd<uint64_t>(sect + 32);
            uint64_t ssize = rd<uint64_t>(sect + 40);
            uint32_t sflags = rd<uint32_t>(sect + 64);
            // Mini includes ISP.mediacapture in dyld's cache. Its name wins
            // over a device provider on disk. Route CMCapture's plug-in path
            // in the private mapping only, leaving the firmware untouched.
            if (camera && !memcmp(sect, "__cstring", 10) && (sflags & 0xff) == 2 &&
                ssize && vm::range_in_guest(saddr, ssize)) {
              constexpr char stock[] = "/System/Library/MediaCapture/ISP.mediacapture";
              constexpr char tablet[] = "/System/Library/MediaCapture/Pad.mediacapture";
              static_assert(sizeof stock == sizeof tablet);
              char provider[path::kMax];
              if (path::resolve(tablet, true, provider) == 0 && access(provider, R_OK) == 0) {
                std::string_view strings(reinterpret_cast<const char*>(saddr), ssize);
                const auto at_name = strings.find(std::string_view(stock, sizeof stock));
                if (at_name != strings.npos && (!at_name || !strings[at_name - 1])) {
                  constexpr size_t pos = sizeof("/System/Library/MediaCapture/") - 1;
                  for (size_t i = 0; i < 3;) {
                    uint64_t addr = saddr + at_name + pos + i;
                    uint64_t aligned = addr & ~3ull;
                    uint32_t value = rd<uint32_t>(reinterpret_cast<const uint8_t*>(aligned));
                    size_t count = std::min<size_t>(3 - i, 4 - (addr - aligned));
                    memcpy(reinterpret_cast<char*>(&value) + (addr - aligned), tablet + pos + i, count);
                    word_patches.emplace_back(aligned, value);
                    i += count;
                  }
                }
              }
              continue;
            }
            if (!(sflags & 0x80000400u) || ssize < 4) continue;
            const auto* w = reinterpret_cast<const uint32_t*>(saddr);
            uint64_t nw = ssize / 4;
            for (uint64_t i = 0; i < nw; ++i) {
              uint32_t insn = w[i];
              if (do_tpidr && (insn & kMrsTpidrMask) == kMrsTpidrEl0) {
                word_patches.emplace_back(saddr + i * 4, kMovFromXzr | (insn & 31u));
                ++total_tpidr;
              } else if (do_svc && insn == kSvcInsn && i + 1 < nw && is_safe_svc_next(w[i + 1])) {
                // Keep sigreturn (184) and indirect syscall (0) on the SIGSYS path so Linux's
                // rt_sigreturn restores all 31 GPRs (including live x17), FPCR/FPSR, and uc_sigmask.
                uint32_t prev = i > 0 ? w[i - 1] : 0;
                bool skip_fast = (prev == 0xD2801710u || prev == 0x52801710u ||  // movz x16/w16, #184
                                  prev == 0xD2800010u || prev == 0x52800010u);   // movz x16/w16, #0
                if (!skip_fast) svc_sites.push_back(saddr + i * 4);
              } else if (do_cssc && (insn & 0xfffffc00u) == 0x5ac01c00u) {
                if ((insn & 31) != 31) cnt32_sites.push_back(saddr + i * 4);
              } else if (do_cssc && ((insn & 0x7ffffc00u) == 0x5ac01800u ||
                                     (insn & 0x7ffffc00u) == 0x5ac02000u)) {
                if ((insn & 31) != 31) cssc_unary_sites.push_back(saddr + i * 4);
              } else if (do_cssc && (insn & 0x7fe0f000u) == 0x1ac06000u) {
                if ((insn & 31) != 31) cssc_sites.push_back(saddr + i * 4);
              } else if (do_cssc && (insn & 0x7ff00000u) == 0x11c00000u) {
                if ((insn & 31) != 31) cssc_imm_sites.push_back(saddr + i * 4);
              } else if (swift && (insn & 0xffe00000u) == 0x9b600000u) {
                const uint32_t rd = insn & 31;
                if (rd != 31 && rd != ((insn >> 5) & 31) && rd != ((insn >> 10) & 31) &&
                    rd != ((insn >> 16) & 31)) swift_multiply.push_back(saddr + i * 4);
              } else if (do_checked_addsub && (insn & 0xbfe0e000u) == 0x9a002000u) {
                const uint32_t dest = insn & 31, base_reg = (insn >> 5) & 31, offset = (insn >> 16) & 31;
                if (dest != 31 && base_reg != 31 && (dest != base_reg || dest != offset)) {
                  auto& sites = dest == base_reg || dest == offset ? checked_in_place_sites : checked_addsub_sites;
                  sites.push_back(saddr + i * 4);
                }
              }
            }
          }
        }
      }
      at += len;
    }

    emit_arithmetic_stubs(cnt32_sites, (kCnt32Words + 1) * sizeof(uint32_t), "CSSC 32-bit population counts",
                          word_patches, encode_cnt32, &cssc_unary_sites);
    emit_arithmetic_stubs(cssc_sites, 14 * sizeof(uint32_t), "CSSC register min/max instructions",
                          word_patches, encode_cssc_minmax, &cssc_unary_sites);
    emit_arithmetic_stubs(cssc_imm_sites, 11 * sizeof(uint32_t), "CSSC immediate min/max instructions",
                          word_patches, encode_cssc_minmax_imm, &cssc_unary_sites);
    emit_arithmetic_stubs(swift_multiply, kMultiplyWords * sizeof(uint32_t),
                          "Swift pointer multiply instructions", word_patches, encode_pointer_multiply);
    if (!cssc_unary_sites.empty()) pending_unary.push_back(std::move(cssc_unary_sites));
    const auto before = word_patches.size();
    emit_checked_pointer_addsub(checked_addsub_sites, name, word_patches);
    if (media && checked_addsub_sites.size() > 4096 && word_patches.size() == before)
      pending_media.push_back(std::move(checked_addsub_sites));
    emit_arithmetic_stubs(checked_in_place_sites, kCheckedInPlaceWords * sizeof(uint32_t),
                          "in-place checked pointer add/subtract instructions", word_patches,
                          emit_checked_pointer_in_place);

    if (!svc_sites.empty() && g_nro_ranges < kMaxRoRanges - 1) {
      uint64_t tramp_len = vm::round_up(0x20 + svc_sites.size() * 24);
      uint64_t tramp = alloc_trampoline_near(svc_sites.front(), svc_sites.back() + 4, tramp_len);
      if (tramp && emit_svc_trampoline(tramp, tramp_len, svc_sites)) {
        if (g_nro_ranges < kMaxRoRanges) {
          g_ro_ranges[g_nro_ranges++] = {tramp, tramp + tramp_len};
        } else {
          g_cache_overflow = true;
        }
        for (size_t i = 0; i < svc_sites.size(); ++i) {
          uint32_t b_insn = 0;
          if (encode_b(svc_sites[i], tramp + 0x20 + i * 16, &b_insn)) {
            word_patches.emplace_back(svc_sites[i], b_insn);
            ++total_svc;
          }
        }
      }
    }
  }

  // Branch reach is limited. On J510, allocating even one page per image
  // for CTZ/ABS first displaced hot pointer arithmetic and min/max stubs
  // from later images. Only use space left after the first pass.
  for (const auto& sites : pending_unary)
    emit_arithmetic_stubs(sites, kUnaryStride, "CSSC CTZ/ABS instructions",
                          word_patches, encode_cssc_unary);
  // A large model library (libBNNS on J510) may not fit in any single
  // reachable gap. Try smaller groups after the UI and syscall paths
  // have their space. Unplaced sites still go through the interpreter.
  for (const auto& sites : pending_media) {
    constexpr size_t group = 4096;
    for (size_t i = 0; i < sites.size(); i += group) {
      const auto end = std::min(i + group, sites.size());
      std::vector<uint64_t> part(sites.begin() + i, sites.begin() + end);
      emit_arithmetic_stubs(part, 10 * sizeof(uint32_t), "media checked pointer instructions",
                            word_patches, encode_checked_pointer_addsub);
    }
  }
  patch_pages_words(word_patches);
  ILOG(kLoad, "fast-svc: patched %zu svc + %zu tpidr_el0 sites in shared cache", total_svc, total_tpidr);
}

}  // namespace

namespace {
struct KnownFile { uint64_t dev, ino; char path[256]; };
KnownFile g_known[16];
int g_nknown;
}  // namespace

void register_file(uint64_t dev, uint64_t ino, const char* guest_path) {
  if (g_nknown < 16) {
    g_known[g_nknown] = {dev, ino, {}};
    snprintf(g_known[g_nknown].path, sizeof g_known[0].path, "%s", guest_path);
    ++g_nknown;
  }
}

const char* known_path(uint64_t dev, uint64_t ino) {
  for (int i = 0; i < g_nknown; ++i)
    if (static_cast<uint32_t>(g_known[i].dev) == static_cast<uint32_t>(dev) && g_known[i].ino == ino)
      return g_known[i].path;
  return nullptr;
}

const char* shared_cache_dir() {
  // iOS keeps the cache in the OS cryptex; watchOS has none and keeps it on the System volume.
  static const char* const kDirs[] = {"/System/Cryptexes/OS/System/Library/Caches/com.apple.dyld",
                                      "/System/Library/Caches/com.apple.dyld"};
  static const char* found = nullptr;
  if (found) return found;
  for (const char* d : kDirs) {
    char guest[path::kMax], host[path::kMax];
    snprintf(guest, sizeof guest, "%s/%s", d, cache_base_name());
    if (path::resolve(guest, true, host) == 0 && access(host, R_OK) == 0) return found = d;
  }
  return found = kDirs[0];
}

void map_shared_cache(const char* guest_dir) {
  g_nknown = 0;
  g_cache = SharedCache{};
  g_nwr_files = 0;
  g_nwr_maps = 0;
  g_nro_ranges = 0;
  g_cache_ready = false;
  g_cache_overflow = false;
  snprintf(g_cache_dir, sizeof g_cache_dir, "%s", guest_dir);
  char host[path::kMax];
  if (path::resolve(guest_dir, true, host) != 0) fatal("cache dir %s", guest_dir);
  DIR* d = opendir(host);
  if (!d) fatal("cache dir %s: %s", host, strerror(errno));
  char main_path[path::kMax];
  snprintf(main_path, sizeof main_path, "%s/%s", host, cache_base_name());
  map_cache_file(main_path, true);
  if (!g_cache.base) fatal("no shared cache at %s", main_path);
  while (dirent* e = readdir(d)) {
    if (!is_cache_file(e->d_name) || strcmp(e->d_name, cache_base_name()) == 0) continue;
    char p[path::kMax];
    snprintf(p, sizeof p, "%s/%s", host, e->d_name);
    map_cache_file(p, false);
  }
  closedir(d);
  if (gpu::present() && identity::watch()) restore_replaced_words(host);
  patch_shared_cache_instructions();
  make_dynamic_region(guest_dir);
  if (g_cache.dynamic_offset && g_cache.dynamic_size) {
    uint64_t daddr = g_cache.base + g_cache.dynamic_offset;
    uint64_t dlen = vm::round_up(g_cache.dynamic_size);
    if ((daddr & (vm::kPage - 1)) == 0 && g_nro_ranges < kMaxRoRanges) {
      g_ro_ranges[g_nro_ranges++] = {daddr, daddr + dlen};
    } else {
      g_cache_overflow = true;
    }
  }
  const int recorded_ranges = g_nro_ranges;
  if (!g_cache_overflow && g_nro_ranges > 0) {
    std::sort(g_ro_ranges, g_ro_ranges + g_nro_ranges,
              [](const vm::Range& a, const vm::Range& b) { return a.lo < b.lo; });
    int merged = 0;
    for (int i = 0; i < g_nro_ranges; ++i) {
      if (merged > 0 && g_ro_ranges[i].lo <= g_ro_ranges[merged - 1].hi) {
        if (g_ro_ranges[i].hi > g_ro_ranges[merged - 1].hi)
          g_ro_ranges[merged - 1].hi = g_ro_ranges[i].hi;
      } else {
        g_ro_ranges[merged++] = g_ro_ranges[i];
      }
    }
    g_nro_ranges = merged;
    bool overlap = false;
    for (int m = 0; m < g_nwr_maps && !overlap; ++m) {
      uint64_t mlo = g_wr_maps[m].addr, mhi = mlo + vm::round_up(g_wr_maps[m].size);
      for (int r = 0; r < g_nro_ranges; ++r) {
        if (mlo < g_ro_ranges[r].hi && g_ro_ranges[r].lo < mhi) { overlap = true; break; }
      }
    }
    if (!overlap) {
      vm::set_ro_cache_ranges(g_ro_ranges, g_nro_ranges);
      g_cache_ready = true;
    }
  }
  logf("ikernel: shared cache: %d ranges before merge, %d after, reuse %s", recorded_ranges,
       g_nro_ranges, g_cache_ready ? "enabled" : "unavailable");
  ILOG(kLoad, "shared cache base %#llx size %#llx dyld %#llx entry %#llx (ro %d ranges, wr %d maps/%d files)",
       (unsigned long long)g_cache.base, (unsigned long long)g_cache.size,
       (unsigned long long)g_cache.dyld_mh, (unsigned long long)g_cache.dyld_entry,
       g_nro_ranges, g_nwr_maps, g_nwr_files);
}

void reset_and_map_shared_cache(const char* guest_dir) {
  if (g_cache_ready && !vm::ro_cache_dirty() && strcmp(guest_dir, g_cache_dir) == 0) {
    vm::reset_keeping(g_ro_ranges, g_nro_ranges);
    g_nknown = 0;
    register_file(g_cache.dev, g_cache.ino, cache_guest_path());
    for (int f = 0; f < g_nwr_files; ++f) {
      int fd = open(g_wr_files[f], O_RDONLY | O_CLOEXEC);
      if (fd < 0) fatal("open %s: %s", g_wr_files[f], strerror(errno));
      for (int m = 0; m < g_nwr_maps; ++m) {
        if (g_wr_maps[m].file_idx != f) continue;
        const WrMap& wm = g_wr_maps[m];
        void* r = mmap(reinterpret_cast<void*>(wm.addr), wm.size, to_host_prot(wm.init_prot),
                       MAP_PRIVATE | MAP_FIXED, fd, static_cast<off_t>(wm.file_off));
        if (r == MAP_FAILED)
          fatal("remap %s @%#llx: %s", g_wr_files[f], (unsigned long long)wm.addr, strerror(errno));
        vm::mark(wm.addr, wm.size, true);
      }
      close(fd);
    }
    ILOG(kLoad, "shared cache reused (%d ro ranges kept, %d wr maps from %d files)",
         g_nro_ranges, g_nwr_maps, g_nwr_files);
    return;
  }
  vm::reset();
  vm::clear_ro_cache_dirty();
  map_shared_cache(guest_dir);
}

void rewrite_tpidrro(uint64_t addr, uint64_t len) {
  // mrs xN, tpidrro_el0 -> mov xN, x18 (guest thread pointer lives in x18);
  // mrs xN, tpidr_el0   -> mov xN, xzr (guest CPU 0; TPIDR_EL0 holds ThreadHost*).
  auto* w = reinterpret_cast<uint32_t*>(addr);
  uint64_t n = len / 4, hits = 0;
  for (uint64_t i = 0; i < n; ++i) {
    if ((w[i] & 0xFFFFFFE0u) == 0xD53BD060u) {
      w[i] = 0xAA1203E0u | (w[i] & 31);
      ++hits;
    } else if ((w[i] & kMrsTpidrMask) == kMrsTpidrEl0) {
      w[i] = kMovFromXzr | (w[i] & 31);
      ++hits;
    }
  }
  if (hits) {
    __builtin___clear_cache(reinterpret_cast<char*>(addr), reinterpret_cast<char*>(addr + len));
    ILOG(kLoad, "rewrote %llu tpidr reads at %#llx", (unsigned long long)hits, (unsigned long long)addr);
  }
}

// Mini logd spends much of its time in a checked pointer loop in its
// executable, outside the shared cache. Only collect instructions in __text.
// Leave aliases, SP and unsupported instructions to the existing emulator.
static void collect_logd_sites(const uint8_t* segment, uint32_t size, uint64_t addr,
                               uint64_t length, std::vector<uint64_t>& sites) {
  if (size < 72 || addr % vm::kPage || length % vm::kPage) return;
  const uint32_t count = rd<uint32_t>(segment + 64);
  if (count > (size - 72) / 80) return;
  for (uint32_t i = 0; i < count; ++i) {
    const auto* section = segment + 72 + 80 * i;
    if (memcmp(section, "__text", 7) || !(rd<uint32_t>(section + 64) & 0x80000400u)) continue;
    const auto start = rd<uint64_t>(section + 32), bytes = rd<uint64_t>(section + 40);
    if (start < addr || start % 4 || bytes > length || start - addr > length - bytes) continue;
    for (uint64_t offset = 0; offset + 4 <= bytes; offset += 4) {
      const auto op = *reinterpret_cast<const uint32_t*>(start + offset);
      if ((op & 0xbfe0e000u) != 0x9a002000u) continue;
      const auto dest = op & 31, base = (op >> 5) & 31, index = (op >> 16) & 31;
      if (dest != 31 && base != 31 && dest != base && dest != index) sites.push_back(start + offset);
    }
  }
}

static int map_macho(const char* guest_path, uint32_t filetype, Image* out) {
  char host[path::kMax];
  if (int e = path::resolve(guest_path, true, host)) return e;
  int fd = open(host, O_RDONLY | O_CLOEXEC);
  if (fd < 0) return darwin::err(errno);
  struct stat st;
  fstat(fd, &st);
  uint64_t base = 0, limit = st.st_size > 0 ? static_cast<uint64_t>(st.st_size) : 0;
  uint8_t fat[8];
  if (pread(fd, fat, 8, 0) == 8) {
    uint32_t magic = be32(fat);
    if (magic == 0xCAFEBABE || magic == 0xCAFEBABF) {
      bool wide = magic == 0xCAFEBABF;
      uint32_t n = be32(fat + 4), entsize = wide ? 32 : 20;
      std::vector<uint8_t> arch(entsize);
      bool found = false;
      for (uint32_t i = 0; i < n && !found; ++i) {
        if (pread(fd, arch.data(), entsize, 8 + static_cast<off_t>(i) * entsize) !=
            static_cast<ssize_t>(entsize))
          break;
        if (be32(arch.data()) != 0x0100000C) continue;
        uint64_t off = wide ? be64(arch.data() + 8) : be32(arch.data() + 8);
        uint64_t size = wide ? be64(arch.data() + 16) : be32(arch.data() + 12);
        if (off <= limit && size <= limit - off) {
          base = off;
          limit = size;
          found = true;
        }
      }
      if (!found) { close(fd); return 8; }
      ILOG(kLoad, "fat %s: slice at %#llx+%#llx", guest_path, (unsigned long long)base,
           (unsigned long long)limit);
    }
  }
  uint8_t hdr[macho::kHeaderSize];
  if (limit < macho::kHeaderSize ||
      pread(fd, hdr, sizeof hdr, static_cast<off_t>(base)) != sizeof hdr) {
    close(fd);
    return 8;  // ENOEXEC
  }
  const macho::Header header = macho::parse_header(hdr);
  if (header.magic != macho::kMagic64 || header.cputype != macho::kCpuTypeArm64 ||
      header.filetype != filetype) {
    close(fd);
    return 8;  // ENOEXEC
  }
  // The header states the command table's size; it has to be in the slice, and the
  // commands inside it (XNU checks both before it reads any command).
  uint32_t ncmds = header.ncmds, sizeofcmds = header.sizeofcmds;
  if (!macho::commands_in_file(sizeofcmds, limit)) {
    close(fd);
    return 8;  // ENOEXEC
  }
  std::vector<uint8_t> command_bytes(sizeofcmds);
  uint8_t* cmds = command_bytes.data();
  if (pread(fd, cmds, sizeofcmds, static_cast<off_t>(base) + macho::kHeaderSize) !=
      static_cast<ssize_t>(sizeofcmds)) { close(fd); return 8; }
  std::vector<uint64_t> logd_sites;
  uint64_t mh = 0, entry = 0;
  const long host_page = sysconf(_SC_PAGESIZE);
  // dyld is linked at 0: slide it to a free range above the executable, as XNU does.
  uint64_t slide = 0, dyld_tramp = 0;
  if (filetype == 7) {
    uint64_t total = 0;
    for (uint32_t i = 0, off = 0; i < ncmds; ++i) {
      uint32_t cmd, size = macho::command_at(cmds, sizeofcmds, off, &cmd);
      if (!size) { close(fd); return 8; }
      if (cmd == 0x19 /* LC_SEGMENT_64 */) {
        if (size < 72 /* sizeof(segment_command_64) */) { close(fd); return 8; }
        uint64_t end = rd<uint64_t>(cmds + off + 24) + rd<uint64_t>(cmds + off + 32);
        if (end > total) total = end;
      }
      off += size;
    }
    uint64_t aligned_total = vm::round_up(total);
    slide = vm::allocate(aligned_total + vm::kPage, 0x104000000ull);
    if (!slide) { close(fd); return 12; }
    dyld_tramp = slide + aligned_total;
  }
  for (uint32_t i = 0, off = 0; i < ncmds; ++i) {
    uint32_t cmd, size = macho::command_at(cmds, sizeofcmds, off, &cmd);
    if (!size) { close(fd); return 8; }
    if (cmd == 0x5 /* LC_UNIXTHREAD */ && size >= 16 + 34 * 8 /* flavor, count, ARM_THREAD_STATE64 */ &&
        rd<uint32_t>(cmds + off + 8) == 6 /* ARM_THREAD_STATE64 */) {
      entry = rd<uint64_t>(cmds + off + 16 + 32 * 8) + slide;  // pc after x0..x28, fp, lr, sp
    }
    if (cmd == 0x19 /* LC_SEGMENT_64 */) {
      if (size < 72 /* sizeof(segment_command_64) */) { close(fd); return 8; }
      const uint8_t* c = cmds + off;
      char name[17] = {};
      memcpy(name, c + 8, 16);
      uint64_t vmaddr = rd<uint64_t>(c + 24) + slide, vmsize = rd<uint64_t>(c + 32);
      uint64_t fileoff = rd<uint64_t>(c + 40), filesize = rd<uint64_t>(c + 48);
      uint32_t initprot = rd<uint32_t>(c + 60);
      if (vmsize && vmaddr >= vm::kGuestLo) {
        if (!vm::range_in_guest(vmaddr, vmsize)) { close(fd); return 8; }
        uint64_t mapped = 0;
        if (filesize) {
          if (base && (fileoff > limit || filesize > limit - fileoff)) { close(fd); return 8; }
          mapped = (filesize + host_page - 1) & ~(host_page - 1);
          int prot = to_host_prot(initprot) | (initprot ? PROT_READ : 0);
          void* r = mmap(reinterpret_cast<void*>(vmaddr), mapped, prot | PROT_WRITE,
                         MAP_PRIVATE | MAP_FIXED, fd, static_cast<off_t>(base + fileoff));
          if (r == MAP_FAILED) { close(fd); return darwin::err(errno); }
          if (mapped > filesize) memset(reinterpret_cast<void*>(vmaddr + filesize), 0, mapped - filesize);
          if (initprot & 4) {
            rewrite_tpidrro(vmaddr, filesize);
            if (filetype == 2 && !strcmp(guest_path, "/usr/libexec/logd") && !strcmp(name, "__TEXT") &&
                filesize <= vmsize && fileoff <= limit && filesize <= limit - fileoff)
              collect_logd_sites(c, size, vmaddr, filesize, logd_sites);
            if (filetype == 7 && dyld_tramp) {
              // Rewrite standalone /usr/lib/dyld's svc #0x80 sites to the adjacent trampoline page.
              auto* w = reinterpret_cast<uint32_t*>(vmaddr);
              uint64_t nw = filesize / 4;
              std::vector<uint64_t> sites;
              for (uint64_t k = 0; k + 1 < nw; ++k) {
                if (w[k] == kSvcInsn && is_safe_svc_next(w[k + 1])) sites.push_back(vmaddr + k * 4);
              }
              constexpr size_t kMaxOnePage = (vm::kPage - 0x20) / 24;
              if (!sites.empty() && sites.size() <= kMaxOnePage &&
                  emit_svc_trampoline(dyld_tramp, vm::kPage, sites)) {
                for (size_t k = 0; k < sites.size(); ++k) {
                  uint32_t b_insn = 0;
                  if (encode_b(sites[k], dyld_tramp + 0x20 + k * 16, &b_insn)) {
                    *reinterpret_cast<uint32_t*>(sites[k]) = b_insn;
                  }
                }
                __builtin___clear_cache(reinterpret_cast<char*>(vmaddr),
                                        reinterpret_cast<char*>(vmaddr + filesize));
                ILOG(kLoad, "fast-svc: patched %zu svc sites in dyld @%#llx", sites.size(),
                     (unsigned long long)dyld_tramp);
                dyld_tramp = 0;  // consumed
              }
            }
          }
          mprotect(r, mapped, prot);
          if (fileoff == 0) mh = vmaddr;
        }
        if (vmsize > mapped) {
          void* r = mmap(reinterpret_cast<void*>(vmaddr + mapped), vmsize - mapped,
                         to_host_prot(initprot), MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0);
          if (r == MAP_FAILED) { close(fd); return darwin::err(errno); }
        }
        vm::mark(vmaddr, vmsize, true);
        ILOG(kLoad, "exe %s %#llx+%#llx prot %u", name, (unsigned long long)vmaddr,
             (unsigned long long)vmsize, initprot);
      }
    }
    off += size;
  }
  close(fd);
  if (!mh) return 8;
  if (!logd_sites.empty()) {
    std::vector<std::pair<uint64_t, uint32_t>> patches;
    emit_arithmetic_stubs(logd_sites, 10 * sizeof(uint32_t), "logd checked pointer instructions",
                          patches, encode_checked_pointer_addsub, nullptr, StubOwner::Executable);
    patch_pages_words(patches);
  }
  out->mh = mh;
  out->entry = entry;
  const uint32_t dev = static_cast<uint32_t>(trap::volume_dev(host));
  register_file(dev, st.st_ino, guest_path);
  out->dev = dev;
  out->ino = st.st_ino;
  return 0;
}

int map_executable(const char* guest_path, Image* out) { return map_macho(guest_path, 2, out); }
int map_dylinker(const char* guest_path, Image* out) { return map_macho(guest_path, 7, out); }

uint64_t build_stack(const Image& exe, const char* guest_path, int argc, const char* const* argv,
                     const char* const* envp, uint64_t* stack_lo, uint64_t* stack_hi, uint32_t main_thread_port) {
  // iOS: a 1 MiB main stack just below the shared region's neighbourhood; we take 8 MiB.
  constexpr uint64_t kSize = 8 << 20;
  constexpr uint64_t kTop = 0x170000000ull;
  uint64_t lo = kTop - kSize;
  if (!vm::is_free(lo - vm::kPage, kSize + vm::kPage)) fatal("stack range taken");
  vm::mark(lo - vm::kPage, kSize + vm::kPage, true);  // guard page stays PROT_NONE
  if (mmap(reinterpret_cast<void*>(lo), kSize, PROT_READ | PROT_WRITE,
           MAP_PRIVATE | MAP_ANONYMOUS | MAP_FIXED, -1, 0) == MAP_FAILED)
    fatal("stack: %s", strerror(errno));
  *stack_lo = lo;
  *stack_hi = kTop;

  uint64_t rnd[6];
  for (size_t filled = 0; filled < sizeof rnd;) {
    ssize_t n = getrandom(reinterpret_cast<unsigned char*>(rnd) + filled, sizeof rnd - filled, 0);
    if (n < 0 && errno == EINTR) continue;
    if (n <= 0) fatal("stack random bytes: %s", n ? strerror(errno) : "short read");
    filled += static_cast<size_t>(n);
  }
  char apple[12][160];
  int napple = 0;
  snprintf(apple[napple++], 160, "executable_path=%s", guest_path);
  snprintf(apple[napple++], 160, "ptr_munge=0x%llx", (unsigned long long)rnd[0]);
  snprintf(apple[napple++], 160, "main_stack=0x%llx,0x%llx,0x%llx,0x%llx",
           (unsigned long long)kTop, (unsigned long long)kSize, (unsigned long long)lo, 0ull);
  snprintf(apple[napple++], 160, "executable_file=0x%llx,0x%llx", (unsigned long long)exe.dev,
           (unsigned long long)exe.ino);
  snprintf(apple[napple++], 160, "dyld_file=0x%llx,0x%llx", (unsigned long long)g_cache.dev,
           (unsigned long long)g_cache.ino);
  snprintf(apple[napple++], 160, "executable_cdhash=%040llx", 0ull);
  snprintf(apple[napple++], 160, "executable_boothash=%040llx", 0ull);
  snprintf(apple[napple++], 160, "arm64e_abi=os");
  snprintf(apple[napple++], 160, "th_port=0x%x", main_thread_port);
  snprintf(apple[napple++], 160, "stack_guard=0x%llx", (unsigned long long)(rnd[1] & ~0xFFull));
  snprintf(apple[napple++], 160, "malloc_entropy=0x%llx,0x%llx", (unsigned long long)rnd[2],
           (unsigned long long)rnd[3]);

  int nenv = 0;
  while (envp && envp[nenv]) ++nenv;

  // Strings at the top, then the pointer block below them.
  uint64_t sp = kTop;
  auto push_str = [&](const char* s) {
    size_t n = strlen(s) + 1;
    sp -= n;
    memcpy(reinterpret_cast<void*>(sp), s, n);
    return sp;
  };
  uint64_t* ptrs = static_cast<uint64_t*>(alloca(sizeof(uint64_t) * (argc + nenv + napple + 8)));
  int np = 0;
  ptrs[np++] = exe.mh;
  ptrs[np++] = static_cast<uint64_t>(argc);
  for (int i = 0; i < argc; ++i) ptrs[np++] = push_str(argv[i]);
  ptrs[np++] = 0;
  for (int i = 0; i < nenv; ++i) ptrs[np++] = push_str(envp[i]);
  ptrs[np++] = 0;
  for (int i = 0; i < napple; ++i) ptrs[np++] = push_str(apple[i]);
  ptrs[np++] = 0;
  sp &= ~15ull;
  sp -= np * 8;
  sp &= ~15ull;
  memcpy(reinterpret_cast<void*>(sp), ptrs, np * 8);
  return sp;
}

}  // namespace idroid::loader
