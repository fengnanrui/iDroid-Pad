// SPDX-License-Identifier: GPL-3.0-or-later

#include "isa_compat.h"

#include <asm/sigcontext.h>
#include <sys/auxv.h>
#include <sys/random.h>
#include <sys/uio.h>
#include <unistd.h>

#include <array>
#include <bit>
#include <cerrno>
#include <cstdint>
#include <cstring>

#include "log.h"
#include "vm.h"

namespace idroid::isa_compat {
namespace {

bool g_jscvt, g_address_pac, g_generic_pac, g_rcpc;
std::array<uint64_t, 2> g_generic_key;

fpsimd_context* fp_context(mcontext_t& m) {
  auto* p = m.__reserved;
  auto* end = p + sizeof m.__reserved;
  while (static_cast<size_t>(end - p) >= sizeof(_aarch64_ctx)) {
    auto* header = reinterpret_cast<_aarch64_ctx*>(p);
    if (header->size < sizeof *header || (header->size & 15) || header->size > end - p)
      break;
    if (header->magic == FPSIMD_MAGIC && header->size == sizeof(fpsimd_context))
      return reinterpret_cast<fpsimd_context*>(p);
    p += header->size;
  }
  return nullptr;
}

// FJCVTZS truncates toward zero modulo 2^32. The Z flag records whether the
// signed conversion was exact, with negative zero treated as inexact.
bool jscvt(mcontext_t& m, uint32_t insn) {
  auto* fp = fp_context(m);
  if (!fp || (fp->fpcr & 3)) return false;  // Alternate FP modes (AH/FIZ).
  const uint64_t bits = fp->vregs[(insn >> 5) & 31];
  const unsigned exponent = (bits >> 52) & 0x7ff;
  const uint64_t fraction = bits & ((1ull << 52) - 1);
  const bool negative = bits >> 63;
  constexpr uint32_t kInvalid = 1u, kInexact = 1u << 4, kInputDenormal = 1u << 7;
  uint32_t result = 0, exception = 0;
  bool exact = bits == 0;

  if (exponent == 0x7ff) {
    exception = kInvalid;
  } else if (exponent < 1023) {
    if (exponent || fraction)
      exception = exponent == 0 && (fp->fpcr & (1u << 24)) ? kInputDenormal : kInexact;
  } else {
    const unsigned shift = exponent - 1023;
    const uint64_t significand = (1ull << 52) | fraction;
    uint64_t magnitude = 0;
    bool integral = true;
    if (shift < 52) {
      const unsigned right = 52 - shift;
      magnitude = significand >> right;
      integral = (significand & ((1ull << right) - 1)) == 0;
    } else if (shift < 84) {
      magnitude = significand << (shift - 52);
    }
    result = static_cast<uint32_t>(negative ? 0 - magnitude : magnitude);
    const bool in_range = shift <= 31 && magnitude <= (negative ? 0x80000000ull : 0x7fffffffull);
    exception = !in_range ? kInvalid : !integral ? kInexact : 0;
    exact = exception == 0;
  }
  if (fp->fpcr & (exception << 8)) return false;  // Trapping FP exceptions.
  fp->fpsr |= exception;
  if ((insn & 31) != 31) m.regs[insn & 31] = result;
  m.pstate = (m.pstate & ~0xf0000000ull) | (exact ? 1ull << 30 : 0);
  m.pc += 4;
  return true;
}

// Software PACGA yields a keyed 32-bit code in the upper half of the result.
// Keep the key across guest forks so related processes compute the same code.
uint64_t generic_code(uint64_t pointer, uint64_t modifier) {
  const auto [k0, k1] = g_generic_key;
  uint64_t v0 = 0x736f6d6570736575ull ^ k0;
  uint64_t v1 = 0x646f72616e646f6dull ^ k1;
  uint64_t v2 = 0x6c7967656e657261ull ^ k0;
  uint64_t v3 = 0x7465646279746573ull ^ k1;
  // SipHash-2-4 over the two 64-bit operands.
  const auto round = [&] {
    v0 += v1;
    v1 = std::rotl(v1, 13) ^ v0;
    v0 = std::rotl(v0, 32);
    v2 += v3;
    v3 = std::rotl(v3, 16) ^ v2;
    v0 += v3;
    v3 = std::rotl(v3, 21) ^ v0;
    v2 += v1;
    v1 = std::rotl(v1, 17) ^ v2;
    v2 = std::rotl(v2, 32);
  };
  for (const uint64_t word : {pointer, modifier, uint64_t{16} << 56}) {
    v3 ^= word;
    round();
    round();
    v0 ^= word;
  }
  v2 ^= 0xff;
  for (unsigned i = 0; i < 4; ++i) round();
  return (v0 ^ v1 ^ v2 ^ v3) & 0xffffffff00000000ull;
}

// The cache already contains unsigned addresses and ikernel disables guest
// address-authentication keys on hosts that implement them. The shared cache's
// authenticated branches, PAC/AUT, XPACD and most LDRAA are rewritten to plain forms when
// it is prepared, and XPACI and the stubs' BRAA where fwprep ran on a host without PAuth
// (tools/fwprep/cache.go: rewriteCode); what reaches here is the LDRAA whose offset no LDR
// takes, corecrypto, and code outside the cache (dyld, the programs).
bool address_pac(mcontext_t& m, uint32_t insn) {
  const uint32_t op = insn & 0xffffe000u;
  const uint32_t unary = insn & 0xffffffe0u;
  if (op == 0xdac10000u || (op == 0xdac12000u && ((insn >> 5) & 31) == 31) ||
      unary == 0xdac143e0u || unary == 0xdac147e0u) {
    m.pc += 4;  // PAC/AUT, their zero-modifier variants, and XPAC.
    return true;
  }

  const uint32_t branch = insn & 0xffdff800u;
  const bool reg_branch = branch == 0xd71f0800u ||
      (branch == 0xd61f0800u && (insn & 31) == 31);
  const bool ret = insn == 0xd65f0bffu || insn == 0xd65f0fffu;
  if (reg_branch || ret) {
    const unsigned reg = ret ? 30 : (insn >> 5) & 31;
    if (reg == 31) return false;
    const uint64_t target = m.regs[reg];
    if ((target & 3) || !vm::range_in_guest(target, 4)) return false;
    if (!ret && (insn & (1u << 21))) m.regs[30] = m.pc + 4;
    m.pc = target;
    return true;
  }

  if ((insn & 0xff200400u) != 0xf8200400u) return false;  // LDRAA/LDRAB.
  const unsigned rn = (insn >> 5) & 31;
  const unsigned rt = insn & 31;
  const bool write_back = insn & (1u << 11);
  if (write_back && rn == rt && rn != 31) return false;
  if (rn == 31 && (m.sp & 15)) return false;
  const int imm = static_cast<int>((insn >> 12) & 0x1ff) - static_cast<int>((insn >> 13) & 0x200);
  const uint64_t addr = (rn == 31 ? m.sp : m.regs[rn]) + imm * 8;
  uint64_t value;
  if (!vm::range_in_guest(addr, sizeof value)) return false;
  iovec local{&value, sizeof value};
  iovec remote{reinterpret_cast<void*>(addr), sizeof value};
  // A bad guest operand should fail without faulting in the host signal handler.
  const int saved_errno = errno;
  const auto bytes = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
  errno = saved_errno;
  if (bytes != sizeof value) return false;
  if (rt != 31) m.regs[rt] = value;
  if (write_back) {
    if (rn == 31) m.sp = addr;
    else m.regs[rn] = addr;
  }
  m.pc += 4;
  return true;
}

// Preserve CPA2 address tags and encode overflow in the architectural poison bit.
uint64_t checked_pointer(uint64_t base, uint64_t result, bool product_overflow) {
  const bool poisoned = ((base >> 55) ^ (base >> 54)) & 1;
  if (poisoned || (result >> 56) != (base >> 56) || product_overflow) {
    constexpr uint64_t tag_and_sign = 0xff80000000000000ull;
    constexpr uint64_t poison = 1ull << 54;
    result = (result & ~(tag_and_sign | poison)) | (base & tag_and_sign);
    if (!(base & (1ull << 55))) result |= poison;
  }
  return result;
}

// The guest uses the unsigned-address mode already used for ARM64e. Support the
// additional address instructions of the ARM64e.x1 slice in that mode.
bool x1_address(mcontext_t& m, uint32_t insn) {
  const uint32_t auth = insn & ~0x400u;  // Ignore the A/B key bit in register forms.
  if (auth == 0xdac1a3feu || auth == 0xdac183feu || auth == 0xdac18bfeu ||
      auth == 0xdac1bbfeu || (auth & 0xfffffc1fu) == 0xdac1901eu ||
      (insn & 0xffc0001fu) == 0xf380001fu) {
    m.pc += 4;  // PAC or AUT, including the 171615 and PC-relative forms.
    return true;
  }
  if ((insn & 0xffc0001fu) == 0x5500001fu ||
      (auth & 0xffffffe0u) == 0xd65f0be0u) {  // RETA/B with the PC modifier.
    const uint64_t target = m.regs[30];
    if ((target & 3) || !vm::range_in_guest(target, 4)) return false;
    m.pc = target;
    return true;
  }
  const unsigned rn = (insn >> 5) & 31, rd = insn & 31, rm = (insn >> 16) & 31;
  const uint64_t right = rm == 31 ? 0 : m.regs[rm];
  if (const uint32_t op = insn & 0xffe0e000u; op == 0x9a002000u || op == 0xda002000u) {
    const uint64_t base = rn == 31 ? m.sp : m.regs[rn];
    const uint64_t offset = right << ((insn >> 10) & 7);
    const uint64_t result = checked_pointer(base, op == 0x9a002000u ? base + offset : base - offset, false);
    if (rd == 31) m.sp = result;
    else m.regs[rd] = result;
  } else if (const uint32_t mul = insn & 0xffe08000u; mul == 0x9b600000u || mul == 0x9b608000u) {
    const unsigned ra = (insn >> 10) & 31;
    const uint64_t base = ra == 31 ? 0 : m.regs[ra];
    const int64_t left = rn == 31 ? 0 : std::bit_cast<int64_t>(m.regs[rn]);
    const __int128 product = static_cast<__int128>(left) * std::bit_cast<int64_t>(right);
    const uint64_t low = static_cast<uint64_t>(product);
    const bool overflow = product != std::bit_cast<int64_t>(low);
    const uint64_t result = checked_pointer(base, mul == 0x9b600000u ? base + low : base - low, overflow);
    if (rd != 31) m.regs[rd] = result;
  } else {
    return false;
  }
  m.pc += 4;
  return true;
}

// Common Short Sequence Compression instructions used by the A20 Pro binaries.
bool cssc(mcontext_t& m, uint32_t insn) {
  const bool wide = (insn >> 31) != 0;
  const uint64_t sign = wide ? 1ull << 63 : 1ull << 31;
  const uint64_t mask = wide ? UINT64_MAX : UINT32_MAX;
  const unsigned rn = (insn >> 5) & 31, rd = insn & 31;
  const uint64_t left = rn == 31 ? 0 : m.regs[rn] & mask;
  uint64_t result;
  if (const auto unary = insn & 0x7ffffc00u; unary == 0x5ac01800u) {
    result = wide ? std::countr_zero(left) : std::countr_zero(static_cast<uint32_t>(left));
  } else if (unary == 0x5ac01c00u) {
    result = std::popcount(left);
  } else if (unary == 0x5ac02000u) {
    result = (left & sign) ? -left : left;
  } else {
    unsigned operation;
    uint64_t right;
    if ((insn & 0x7ff00000u) == 0x11c00000u) {
      operation = (insn >> 18) & 3;
      const unsigned immediate = (insn >> 10) & 0xff;
      right = !(operation & 1) && (immediate & 0x80) ? (mask & ~0xffull) | immediate : immediate;
    } else if ((insn & 0x7fe0f000u) == 0x1ac06000u) {
      operation = (insn >> 10) & 3;
      const unsigned rm = (insn >> 16) & 31;
      right = rm == 31 ? 0 : m.regs[rm] & mask;
    } else {
      return false;
    }
    const uint64_t bias = operation & 1 ? 0 : sign;
    const bool left_less = (left ^ bias) < (right ^ bias);
    result = left_less == ((operation & 2) != 0) ? left : right;
  }
  if (rd != 31) m.regs[rd] = result & mask;
  m.pc += 4;
  return true;
}

// LDAPR{B,H}: a load-acquire, done as LDAR's stronger one. The shared cache's are LDAR
// already where fwprep ran on a host without RCpc (tools/fwprep/cache.go); this is for the
// rest (corecrypto, dyld, the programs).
bool ldapr(mcontext_t& m, uint32_t insn) {
  const unsigned size = 1u << (insn >> 30);
  const unsigned rn = (insn >> 5) & 31;
  const unsigned rt = insn & 31;
  const uint64_t addr = rn == 31 ? m.sp : m.regs[rn];
  // What the hardware would fault on faults here too: unaligned, or not readable (looked at
  // without touching it, so as not to fault in the signal handler).
  if ((addr & (size - 1)) || !vm::range_in_guest(addr, size)) return false;
  uint64_t probe;
  iovec local{&probe, size};
  iovec remote{reinterpret_cast<void*>(addr), size};
  const int saved_errno = errno;
  const auto bytes = process_vm_readv(getpid(), &local, 1, &remote, 1, 0);
  errno = saved_errno;
  if (bytes != static_cast<ssize_t>(size)) return false;
  uint64_t value;
  switch (size) {
    case 1: value = __atomic_load_n(reinterpret_cast<uint8_t*>(addr), __ATOMIC_ACQUIRE); break;
    case 2: value = __atomic_load_n(reinterpret_cast<uint16_t*>(addr), __ATOMIC_ACQUIRE); break;
    case 4: value = __atomic_load_n(reinterpret_cast<uint32_t*>(addr), __ATOMIC_ACQUIRE); break;
    default: value = __atomic_load_n(reinterpret_cast<uint64_t*>(addr), __ATOMIC_ACQUIRE); break;
  }
  if (rt != 31) m.regs[rt] = value;
  m.pc += 4;
  return true;
}

}  // namespace

void init() {
  const unsigned long hwcap = getauxval(AT_HWCAP);
  g_jscvt = !(hwcap & HWCAP_JSCVT);
  g_address_pac = !(hwcap & HWCAP_PACA);
  g_generic_pac = !(hwcap & HWCAP_PACG);
  g_rcpc = !(hwcap & HWCAP_LRCPC);
  if (g_generic_pac && getrandom(g_generic_key.data(), sizeof g_generic_key, 0) != sizeof g_generic_key)
    fatal("cannot initialize software PACGA key");
  if (g_jscvt || g_address_pac || g_generic_pac || g_rcpc)
    ILOG(kLoad, "software ARM64 instructions:%s%s%s%s", g_jscvt ? " JSCVT" : "",
         g_address_pac ? " address PAuth" : "", g_generic_pac ? " PACGA" : "", g_rcpc ? " RCpc" : "");
}

// The host lets a guest read these counters only where its kernel enables them at EL0 (CNTKCTL_EL1),
// and Android leaves the physical counter off: a guest that times its frames reads CNTPCT_EL0 and
// takes SIGILL. Both counters count the same ticks at the same rate, so the physical one answers
// with the virtual one's reading, and CNTFRQ_EL0 with the host's rate.
static uint64_t host_counter() {
  uint64_t v;
  asm volatile("isb; mrs %0, cntvct_el0" : "=r"(v));
  return v;
}

static uint64_t host_frequency() {
  uint64_t f;
  asm volatile("mrs %0, cntfrq_el0" : "=r"(f));
  return f;
}

bool emulate(ucontext_t* uc) {
  auto& m = uc->uc_mcontext;
  uint32_t insn;
  memcpy(&insn, reinterpret_cast<void*>(m.pc), sizeof insn);
  if (x1_address(m, insn)) return true;
  if (cssc(m, insn)) return true;
  // Before the feature flags: a host that has all of JSCVT, PAuth and RCpc still traps these.
  const uint32_t op = insn & 0xffffffe0u;
  if (op == 0xd53be000u ||  // mrs xN, CNTFRQ_EL0
      op == 0xd53be020u ||  // mrs xN, CNTPCT_EL0
      op == 0xd53be040u) {  // mrs xN, CNTVCT_EL0
    const unsigned rt = insn & 31;
    if (rt != 31) m.regs[rt] = op == 0xd53be000u ? host_frequency() : host_counter();
    m.pc += 4;
    return true;
  }
  if (!g_jscvt && !g_address_pac && !g_generic_pac && !g_rcpc) return false;
  if (g_jscvt && (insn & 0xfffffc00u) == 0x1e7e0000u)
    return jscvt(m, insn);
  if (g_generic_pac && (insn & 0xffe0fc00u) == 0x9ac03000u) {
    const unsigned rd = insn & 31;
    const unsigned rn = (insn >> 5) & 31;
    const unsigned rm = (insn >> 16) & 31;
    if (rd != 31) m.regs[rd] = generic_code(rn == 31 ? 0 : m.regs[rn], rm == 31 ? m.sp : m.regs[rm]);
    m.pc += 4;
    return true;
  }
  if (g_rcpc && (insn & 0x3ffffc00u) == 0x38bfc000u)
    return ldapr(m, insn);
  return g_address_pac && address_pac(m, insn);
}

}  // namespace idroid::isa_compat
