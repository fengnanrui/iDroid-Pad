// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/blacktop/go-plist"
)

// upgradeV02 updates a prepared root without re-extracting the firmware. Restore
// only the four jobs that v0.2 brought back, retaining the live job cache and
// preferences. Each replacement is atomic and the operation is safe to repeat.
func upgradeV02(root string) error {
	xpc := filepath.Join(root, "System/Library/xpc")
	cache := filepath.Join(xpc, "launchd.plist")
	varDir := filepath.Join(root, "private/var")
	disabledPath := filepath.Join(varDir, "db/com.apple.xpc.launchd/disabled.plist")
	globalPath := filepath.Join(varDir, "Managed Preferences/mobile/.GlobalPreferences.plist")
	read := func(path string, optional bool) (map[string]any, error) {
		raw, err := os.ReadFile(path)
		if optional && os.IsNotExist(err) {
			return map[string]any{}, nil
		}
		if err != nil {
			return nil, err
		}
		var doc map[string]any
		if _, err = plist.Unmarshal(raw, &doc); err != nil || doc == nil {
			return nil, fmt.Errorf("invalid plist at %s", path)
		}
		return doc, nil
	}
	current, err := read(cache, false)
	if err != nil {
		return err
	}
	original, err := read(cache+".orig", false)
	if err != nil {
		return err
	}
	disabled, err := read(disabledPath, true)
	if err != nil {
		return err
	}
	global, err := read(globalPath, true)
	if err != nil {
		return err
	}

	pruneLaunchdDoc(original)
	jobs, ok := current["LaunchDaemons"].(map[string]any)
	if !ok {
		return fmt.Errorf("no LaunchDaemons in %s", cache)
	}
	source, _ := original["LaunchDaemons"].(map[string]any)
	for _, label := range []string{"com.apple.nanoregistryd", "com.apple.nanoregistrylaunchd", "com.apple.dasd", "com.apple.assistantd"} {
		key := "/System/Library/LaunchDaemons/" + label + ".plist"
		job, _ := source[key].(map[string]any)
		if job["Label"] != label {
			return fmt.Errorf("missing %s in original firmware cache", label)
		}
		jobs[key] = job
		delete(disabled, label)
	}
	if _, exists := global["CAEnableDeepFramebuffer"]; !exists {
		global["CAEnableDeepFramebuffer"] = false
	}
	for _, update := range []struct {
		path string
		doc  map[string]any
	}{{cache, current}, {disabledPath, disabled}, {globalPath, global}} {
		if err := replacePlist(update.path, update.doc); err != nil {
			return err
		}
	}
	return nil
}

func replacePlist(path string, doc map[string]any) error {
	data, err := plist.Marshal(doc, plist.BinaryFormat)
	if err != nil {
		return err
	}
	dir := filepath.Dir(path)
	if err := os.MkdirAll(dir, 0755); err != nil {
		return err
	}
	f, err := os.CreateTemp(dir, ".upgrade-*")
	if err != nil {
		return err
	}
	defer os.Remove(f.Name())
	defer f.Close()
	mode := os.FileMode(0644)
	if info, err := os.Stat(path); err == nil {
		mode = info.Mode().Perm()
	}
	if err := f.Chmod(mode); err != nil {
		return err
	}
	if _, err := f.Write(data); err != nil {
		return err
	}
	if err := f.Close(); err != nil {
		return err
	}
	return os.Rename(f.Name(), path)
}
