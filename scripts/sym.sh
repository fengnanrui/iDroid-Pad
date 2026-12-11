#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later

# Symbolizes guest addresses against the firmware's shared cache: scripts/sym.sh ADDR...
C="$(dirname "$0")/../work/fw/24B8156-iPad19,1/24B8156__iPad19,1/dyld_shared_cache_arm64e_x1"
for a in "$@"; do printf '%s ' "$a"; ipsw dyld a2s "$C" "$a" 2>/dev/null | tail -1; done
