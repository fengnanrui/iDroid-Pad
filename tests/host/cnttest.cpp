// SPDX-License-Identifier: GPL-3.0-or-later
// Execute the loader's CNT Wd, Wn translation on the Android host.
#include <sys/mman.h>
#include <unistd.h>

#include <bit>
#include <cstdint>
#include <cstdio>
#include <random>

#include "../../kernel/cnt32.h"

int main() {
  using namespace idroid::loader;
  const auto size = static_cast<size_t>(sysconf(_SC_PAGESIZE));
  auto* code = static_cast<uint32_t*>(mmap(nullptr, size, PROT_READ | PROT_WRITE,
                                           MAP_PRIVATE | MAP_ANONYMOUS, -1, 0));
  if (code == MAP_FAILED) return 1;
  if (emit_cnt32(0xdac01c00, code) || emit_cnt32(0x5ac01c1f, code) || emit_cnt32(0x5ac01800, code))
    return 2;  // X input, discarded result and CTZ are not this lowering.
  std::mt19937_64 random(0x24b8156);
  using Operation = uint64_t (*)(uint64_t, uint64_t, uint64_t*, uint64_t);
  for (unsigned source : {0u, 1u, 31u}) {
    if (mprotect(code, size, PROT_READ | PROT_WRITE)) return 3;
    code[0] = 0xd51b4203;  // msr nzcv, x3
    if (!emit_cnt32(0x5ac01c00 | (source << 5), code + 1)) return 4;
    code[1 + kCnt32Words] = 0xd53b4203;  // mrs x3, nzcv
    code[2 + kCnt32Words] = 0xf9000043;  // str x3, [x2]
    code[3 + kCnt32Words] = 0xd65f03c0;  // ret
    __builtin___clear_cache(reinterpret_cast<char*>(code), reinterpret_cast<char*>(code + kCnt32Words + 4));
    if (mprotect(code, size, PROT_READ | PROT_EXEC)) return 5;
    for (unsigned i = 0; i < 100000; ++i) {
      const uint64_t value = i < 65536 ? i * 0x10001ull : random();
      const uint64_t flags = static_cast<uint64_t>(i % 16) << 28;
      uint64_t after = 0;
      const auto got = reinterpret_cast<Operation>(code)(source == 0 ? value : ~value, value, &after, flags);
      const uint64_t want = std::popcount(static_cast<uint32_t>(source == 31 ? 0 : value));
      if (got != want || flags != after) {
        fprintf(stderr, "CNT w0, w%u failed for input %#x and flags %#x\n", source,
                static_cast<unsigned>(value), static_cast<unsigned>(flags));
        return 6;
      }
    }
  }
  munmap(code, size);
  puts("ok CNT32 aliasing, distinct source, zero register and NZCV");
}
