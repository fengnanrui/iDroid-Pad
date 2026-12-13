#!/usr/bin/env bash
# SPDX-License-Identifier: GPL-3.0-or-later
set -euo pipefail

DATA="${IDROID_DATA:-/data}"
DEVICE="${IDROID_DEVICE:-iPad19,1}"
case "$DEVICE" in
  iPad19,1|Watch7,1) ;;
  *) printf '[idroid] unsupported device: %s\n' "$DEVICE" >&2; exit 1 ;;
esac
FW_DIR="$DATA/firmware"
ROOT_DIR="$DATA/$DEVICE/root"
LEGACY_ROOT="$DATA/root"
if [ ! -e "$ROOT_DIR" ] && [ -f "$LEGACY_ROOT/.system-volume" ] &&
   [ -f "$LEGACY_ROOT/private/var/.data-volume" ] &&
   grep -Fxq "machine=$DEVICE" "$LEGACY_ROOT/System/Library/Caches/idroid/identity" 2>/dev/null; then
  ROOT_DIR="$LEGACY_ROOT"
fi
PANEL_PORT="${IDROID_PANEL_PORT:-27042}"
WEB_PORT="${IDROID_WEB_PORT:-8080}"
REFRESH="${IDROID_REFRESH:-60}"

mkdir -p "$FW_DIR"

if [ ! -f "$ROOT_DIR/.system-volume" ] || [ ! -f "$ROOT_DIR/private/var/.data-volume" ]; then
  echo "[idroid] rootfs not initialized in $ROOT_DIR (device=$DEVICE)"
  LOCAL_IPSW="$(python3 /opt/idroid/docker/fetch-firmware.py --device "$DEVICE" --out "$FW_DIR" --find-local)"
  KEEP_FLAG=()
  if [ "${IDROID_KEEP_FIRMWARE:-1}" = "1" ]; then
    KEEP_FLAG=(-keep)
  fi
  if [ -n "$LOCAL_IPSW" ]; then
    echo "[idroid] installing from local IPSW: $LOCAL_IPSW"
    fwprep install -local-ipsw -firmware "$FW_DIR" -root "$ROOT_DIR" -ikernel /usr/local/bin/ikernel -device "$DEVICE" "${KEEP_FLAG[@]}" < "$LOCAL_IPSW"
  else
    python3 /opt/idroid/docker/fetch-firmware.py --device "$DEVICE" --out "$FW_DIR"
    echo "[idroid] preparing iOS rootfs with fwprep install..."
    fwprep install -firmware "$FW_DIR" -root "$ROOT_DIR" -ikernel /usr/local/bin/ikernel -device "$DEVICE" "${KEEP_FLAG[@]}"
  fi
fi

# Install optional guest components if mounted under /opt/idroid/guest
REFRESH_JOBS=0
if [ -f /opt/idroid/guest/idroid-dns ]; then
  mkdir -p "$ROOT_DIR/usr/libexec"
  cp -f /opt/idroid/guest/idroid-dns "$ROOT_DIR/usr/libexec/idroid-dns"
  chmod 755 "$ROOT_DIR/usr/libexec/idroid-dns"
  REFRESH_JOBS=1
fi

if [ -f /opt/idroid/guest/idroid-installd ]; then
  mkdir -p "$ROOT_DIR/usr/libexec"
  cp -f /opt/idroid/guest/idroid-installd "$ROOT_DIR/usr/libexec/idroid-installd"
  chmod 755 "$ROOT_DIR/usr/libexec/idroid-installd"
  REFRESH_JOBS=1
fi

if [ -f /opt/idroid/guest/iDroidAudio.driver/iDroidAudio ] && [ -f /opt/idroid/guest/iDroidAudio.driver/Info.plist ]; then
  HAL_DIR="$ROOT_DIR/Library/Audio/Plug-Ins/HAL/iDroidAudio.driver"
  mkdir -p "$HAL_DIR"
  cp -f /opt/idroid/guest/iDroidAudio.driver/iDroidAudio "$HAL_DIR/iDroidAudio"
  cp -f /opt/idroid/guest/iDroidAudio.driver/Info.plist "$HAL_DIR/Info.plist"
  chmod 755 "$HAL_DIR/iDroidAudio"
  chmod 644 "$HAL_DIR/Info.plist"
fi

if [ "$REFRESH_JOBS" = "1" ]; then
  fwprep job -root "$ROOT_DIR" >/dev/null || true
fi

if [ "$WEB_PORT" != "0" ]; then
  python3 /opt/idroid/docker/web-panel.py \
    --panel-host 127.0.0.1 \
    --panel-port "$PANEL_PORT" \
    --listen-host 0.0.0.0 \
    --listen-port "$WEB_PORT" &
fi

KERNEL_ARGS=(--root "$ROOT_DIR" --panel-port "$PANEL_PORT" --refresh "$REFRESH")
if [ "$DEVICE" = "iPad19,1" ]; then
  # Match the Android app's CPU compositor path for the Mini.
  KERNEL_ARGS+=(--guest-env CA_DISABLE_ASYNCHRONOUS=1)
fi
if [ "$#" -gt 0 ]; then
  exec ikernel "${KERNEL_ARGS[@]}" "$@"
fi

# shellcheck disable=SC2086
exec ikernel "${KERNEL_ARGS[@]}" ${IDROID_ARGS:-} /sbin/launchd
