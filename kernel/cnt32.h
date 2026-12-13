// SPDX-License-Identifier: GPL-3.0-or-later
#pragma once

#include <cstdint>

namespace idroid::loader {

constexpr unsigned kCnt32Words = 15;

// CNT Wd, Wn is frequent in the log compressor. Use only the destination,
// including when Wd == Wn. For fields of width 1 and 2, put the even fields
// in the upper half of Xd, aligned with the odd fields below. Add the two
// halves in parallel, leaving counts in fields twice as wide. The last
// three reductions have enough headroom to add before masking. No flags,
// vector registers or stack space are touched. 64-bit CNT stays emulated.
inline bool emit_cnt32(uint32_t insn, uint32_t* words) {
  const uint32_t rd = insn & 31, rn = (insn >> 5) & 31;
  if ((insn & 0xfffffc00u) != 0x5ac01c00u || rd == 31) return false;
  const uint32_t pair = (rd << 5) | rd, triple = (rd << 16) | pair;
  words[0] = 0x2a0003e0u | (rn << 16) | rd;  // mov wd, wn
  words[1] = 0xaa008400u | triple;           // orr xd, xd, xd, lsl #33
  words[2] = 0x9201f000u | pair;             // and xd, xd, #0xaaaaaaaaaaaaaaaa
  words[3] = 0xd341fc00u | pair;             // lsr xd, xd, #1
  words[4] = 0x8b408000u | triple;           // add xd, xd, xd, lsr #32
  words[5] = 0x2a0003e0u | (rd << 16) | rd; // mov wd, wd
  words[6] = 0xaa008800u | triple;           // orr xd, xd, xd, lsl #34
  words[7] = 0x9202e400u | pair;             // and xd, xd, #0xcccccccccccccccc
  words[8] = 0xd342fc00u | pair;             // lsr xd, xd, #2
  words[9] = words[4];
  words[10] = 0x0b401000u | triple;           // add wd, wd, wd, lsr #4
  words[11] = 0x1200cc00u | pair;             // and wd, wd, #0x0f0f0f0f
  words[12] = 0x0b402000u | triple;           // add wd, wd, wd, lsr #8
  words[13] = 0x0b404000u | triple;           // add wd, wd, wd, lsr #16
  words[14] = 0x12001400u | pair;             // and wd, wd, #63
  return true;
}

}  // namespace idroid::loader
