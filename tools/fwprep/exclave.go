// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"fmt"
	"os"
	"path/filepath"
)

const exclaveRoot = "private/preboot/Cryptexes/ExclaveOS"

var exclaveAssetDirs = []string{
	"System/ExclaveKit/System/Library/PrivateFrameworks/SILManagerAssets.framework",
	"System/ExclaveKit/System/Library/Frameworks/SILManagerComponent.framework/secureindicatorassets",
}

// SILManager loads its camera and microphone indicator manifest from the
// ExclaveOS Cryptex on J510AP, even when no ExclaveOS services are running.
// Publish both original asset directories only after they have been verified
// and unpacked. Keep the existing System and Data volumes in place.
func stageExclaveAssets(root string, open func(string) (*image, error)) error {
	dest := filepath.Join(root, exclaveRoot)
	if exclaveAssetsReady(dest) {
		return nil
	}
	img, err := open(exclaveImage)
	if err != nil {
		return err
	}
	defer img.Close()
	if err := os.MkdirAll(filepath.Dir(dest), 0755); err != nil {
		return err
	}
	staging, err := os.MkdirTemp(filepath.Dir(dest), ".exclave-assets-")
	if err != nil {
		return err
	}
	defer os.RemoveAll(staging)
	for _, dir := range exclaveAssetDirs {
		if err := extract(img, dir, filepath.Join(staging, dir), extractOptions{}, nil); err != nil {
			return err
		}
	}
	if !exclaveAssetsReady(staging) {
		return fmt.Errorf("ExclaveOS is missing the indicator manifest or its assets")
	}
	if err := os.Rename(staging, dest); err != nil && !exclaveAssetsReady(dest) {
		return err
	}
	return nil
}

func exclaveAssetsReady(dest string) bool {
	for _, dir := range exclaveAssetDirs {
		for _, file := range []string{"cam_mic.bin", "cam_mic.plist", "cam_mic_constraints.plist"} {
			info, err := os.Stat(filepath.Join(dest, dir, file))
			if err != nil || !info.Mode().IsRegular() || info.Size() == 0 {
				return false
			}
		}
	}
	return true
}

func exclaveAssetsCmd(args []string) error {
	if len(args) != 2 {
		usage()
	}
	root, archive := args[0], args[1]
	if _, err := os.Stat(filepath.Join(root, ".system-volume")); err != nil {
		return fmt.Errorf("expected an installed Mini system: %w", err)
	}
	step("exclave")
	if err := stageExclaveAssets(root, func(string) (*image, error) {
		return openImage(archive)
	}); err != nil {
		return err
	}
	step("done")
	return nil
}
