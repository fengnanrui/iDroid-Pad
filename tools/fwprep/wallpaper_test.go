// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"
	"testing"

	"github.com/blacktop/go-plist"
)

func TestRepairDefaultWallpaper(t *testing.T) {
	for _, hasOriginal := range []bool{true, false} {
		name := "fallback"
		if hasOriginal {
			name = "existing default"
		}
		t.Run(name, func(t *testing.T) {
			root := t.TempDir()
			base := filepath.Join(root, "Library/Wallpaper")
			write := func(rel string, data map[string]any) {
				t.Helper()
				path := filepath.Join(base, rel)
				if err := os.MkdirAll(filepath.Dir(path), 0755); err != nil {
					t.Fatal(err)
				}
				if err := writePlist(path, data); err != nil {
					t.Fatal(err)
				}
			}
			write("DefaultWallpapers~ipad.plist", map[string]any{
				"default": map[string]any{"collectionIdentifier": "original", "wallpaperIdentifier": 7570},
				"extra":   "keep",
			})
			write("Collections/Original.wallpaperCollection/WallpaperCollection.plist", map[string]any{"identifier": "original"})
			if hasOriginal {
				write("Collections/Original.wallpaperCollection/Wallpapers/7570.Test.wallpaper/Wallpaper.plist", map[string]any{"identifier": 7570})
			}
			mini := "Collections/Mini-J510-J511.wallpaperCollection/"
			write(mini+"WallpaperCollection.plist", map[string]any{"identifier": "mini"})
			asset := filepath.Join(base, mini+"Wallpapers/1940.Mini_Cobalt-J510-J511.wallpaper/wallpaper.ca/assets/Mini_Cobalt.HEIC")
			if err := os.MkdirAll(filepath.Dir(asset), 0755); err != nil {
				t.Fatal(err)
			}
			if err := os.WriteFile(asset, []byte("fixture"), 0644); err != nil {
				t.Fatal(err)
			}
			for i := 0; i < 2; i++ {
				if err := repairDefaultWallpaper(root); err != nil {
					t.Fatal(err)
				}
			}
			raw, err := os.ReadFile(filepath.Join(base, "DefaultWallpapers~ipad.plist"))
			if err != nil {
				t.Fatal(err)
			}
			var result map[string]any
			if _, err := plist.Unmarshal(raw, &result); err != nil {
				t.Fatal(err)
			}
			want, id := "mini", "1940"
			if hasOriginal {
				want, id = "original", "7570"
			}
			selected, ok := result["default"].(map[string]any)
			if !ok || selected["collectionIdentifier"] != want || fmt.Sprint(selected["wallpaperIdentifier"]) != id || result["extra"] != "keep" {
				t.Fatalf("unexpected defaults: %+v", result)
			}
		})
	}
}
