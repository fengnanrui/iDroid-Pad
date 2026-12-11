#!/bin/sh
# SPDX-License-Identifier: GPL-3.0-or-later
# Run Go with the pinned go-apfs source and the SHA3-256 compatibility patch.
set -eu
cd "$(dirname "$0")"
module=github.com/blacktop/go-apfs
go mod download "$module"
apfs_source="$(go list -m -f '{{.Dir}}' "$module")"
sandbox="$(mktemp -d "${TMPDIR:-/tmp}/idroid-apfs.XXXXXX")"
trap 'rm -rf "$sandbox"' EXIT
cp -R "$apfs_source" "$sandbox/apfs"
chmod -R u+w "$sandbox/apfs"
patch --batch --fuzz=0 -s -d "$sandbox/apfs" -p1 < patches/go-apfs-sha3.diff
cp go.mod "$sandbox/fwprep.mod"
cp go.sum "$sandbox/fwprep.sum"
go mod edit -modfile="$sandbox/fwprep.mod" -replace="$module=$sandbox/apfs"
action="$1"
shift
go "$action" -modfile="$sandbox/fwprep.mod" "$@"
