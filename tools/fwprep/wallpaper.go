// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"

	"github.com/blacktop/go-plist"
)

// The Mini 8 IPSW ships asset metadata for its default wallpaper without the
// underlying bundle. Use the stock on-disk Mini wallpaper in this case. The
// system default is independent of any wallpaper saved by the user.
func repairDefaultWallpaper(root string) error {
	wallpaper := filepath.Join(root, "Library/Wallpaper")
	defaultsPath := filepath.Join(wallpaper, "DefaultWallpapers~ipad.plist")
	raw, err := os.ReadFile(defaultsPath)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	var defaults map[string]any
	if _, err := plist.Unmarshal(raw, &defaults); err != nil {
		return err
	}
	selected, ok := defaults["default"].(map[string]any)
	if !ok {
		return nil
	}
	collectionID, hasCollection := selected["collectionIdentifier"].(string)
	wallpaperID, hasWallpaper := selected["wallpaperIdentifier"].(uint64)
	if !hasCollection || !hasWallpaper {
		return nil
	}

	collections := filepath.Join(wallpaper, "Collections")
	entries, err := os.ReadDir(collections)
	if os.IsNotExist(err) {
		return nil
	}
	if err != nil {
		return err
	}
	for _, entry := range entries {
		if !entry.IsDir() {
			continue
		}
		bundle := filepath.Join(collections, entry.Name())
		metadata, err := os.ReadFile(filepath.Join(bundle, "WallpaperCollection.plist"))
		if err != nil {
			continue
		}
		var collection map[string]any
		if _, err := plist.Unmarshal(metadata, &collection); err != nil || collection["identifier"] != collectionID {
			continue
		}
		path := filepath.Join(bundle, "Wallpapers", fmt.Sprintf("%d.*.wallpaper", wallpaperID), "Wallpaper.plist")
		if matches, err := filepath.Glob(path); err == nil && len(matches) != 0 {
			return nil
		}
		break
	}
	mini := filepath.Join(collections, "Mini-J510-J511.wallpaperCollection")
	asset := filepath.Join(mini, "Wallpapers/1940.Mini_Cobalt-J510-J511.wallpaper/wallpaper.ca/assets/Mini_Cobalt.HEIC")
	if info, err := os.Stat(asset); err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
		return nil
	}
	metadata, err := os.ReadFile(filepath.Join(mini, "WallpaperCollection.plist"))
	if err != nil {
		return err
	}
	var stock map[string]any
	if _, err := plist.Unmarshal(metadata, &stock); err != nil {
		return err
	}
	stockID, ok := stock["identifier"].(string)
	if !ok || stockID == "" {
		return fmt.Errorf("Mini wallpaper collection has no identifier")
	}
	selected["collectionIdentifier"] = stockID
	selected["wallpaperIdentifier"] = 1940
	raw, err = plist.Marshal(defaults, plist.BinaryFormat)
	if err != nil {
		return err
	}
	return writeFileAtomic(defaultsPath, raw)
}
