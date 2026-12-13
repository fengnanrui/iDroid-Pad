// SPDX-License-Identifier: GPL-3.0-or-later

// Which device the firmware in the root is for: what sysctl and the framebuffer report.
// fwprep writes it beside the IOKit registry (/System/Library/Caches/idroid/identity, lines
// of key=value) from the device tree and the root's SystemVersion.plist; a root without
// the file is an iPad mini root prepared with an earlier app build.
#pragma once
#include <cstdint>

namespace idroid::identity {

struct Identity {
  char machine[32] = "iPad19,1";      // hw.machine, hw.product
  char board[32] = "J510AP";             // hw.model, hw.target
  char target_type[32] = "J510";         // hw.targettype
  char hostname[32] = "iPad";
  char os_build[32] = "24B8156";         // kern.osversion
  char os_version[32] = "27.2.1";       // kern.osproductversion
  char kern_version[192] =
      "Darwin Kernel Version 27.2.0; iDroid ARM64 virtual kernel";
  uint32_t panel_width = 1512, panel_height = 2316, panel_ppi = 326;
};

// Read once a process, from the root set at start.
const Identity& get();
// Whether the root contains watchOS.
bool watch();

}  // namespace idroid::identity
