// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestUpgradeV02KeepsPreparedData(t *testing.T) {
	root := t.TempDir()
	base := filepath.Join(root, "System/Library/xpc/launchd.plist")
	preferences := filepath.Join(root, "private/var/Managed Preferences/mobile/.GlobalPreferences.plist")
	disabled := filepath.Join(root, "private/var/db/com.apple.xpc.launchd/disabled.plist")
	labels := []string{"com.apple.nanoregistryd", "com.apple.nanoregistrylaunchd", "com.apple.dasd", "com.apple.assistantd"}
	original := map[string]any{}
	for _, label := range labels {
		original["/System/Library/LaunchDaemons/"+label+".plist"] = map[string]any{"Label": label}
	}
	write := func(path string, data map[string]any) {
		t.Helper()
		if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
			t.Fatal(err)
		}
		if err := writePlist(path, data); err != nil {
			t.Fatal(err)
		}
	}
	read := func(path string) map[string]any {
		t.Helper()
		b, err := os.ReadFile(path)
		if err != nil {
			t.Fatal(err)
		}
		var d map[string]any
		if _, err := plist.Unmarshal(b, &d); err != nil {
			t.Fatal(err)
		}
		return d
	}
	write(base, map[string]any{"LaunchDaemons": map[string]any{"user-job": map[string]any{"Label": "user-job"}}})
	write(preferences, map[string]any{"user-setting": true})
	write(disabled, map[string]any{"user-job": true, labels[0]: true})
	if upgradeV02(root) == nil {
		t.Fatal("missing original launchd cache accepted")
	}
	if _, ok := read(preferences)["CAEnableDeepFramebuffer"]; ok {
		t.Fatal("settings modified before validation")
	}
	write(base+".orig", map[string]any{"LaunchDaemons": original})
	for i := 0; i < 2; i++ {
		if err := upgradeV02(root); err != nil {
			t.Fatal(err)
		}
	}
	jobs := read(base)["LaunchDaemons"].(map[string]any)
	if len(jobs) != 5 || jobs["user-job"] == nil {
		t.Fatal("existing or restored jobs missing")
	}
	d := read(disabled)
	if len(d) != 1 || d["user-job"] != true {
		t.Fatal("unrelated disabled job changed")
	}
	p := read(preferences)
	if p["user-setting"] != true || p["CAEnableDeepFramebuffer"] != false {
		t.Fatal("framebuffer settings did not merge")
	}
}
