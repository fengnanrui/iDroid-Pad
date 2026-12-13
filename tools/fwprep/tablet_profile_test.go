// SPDX-License-Identifier: GPL-3.0-or-later
package main

import (
	"os"
	"path/filepath"
	"strconv"
	"strings"
	"testing"
)

// The Android range downloader counts compressed bytes. The local IPSW installer
// checks uncompressed bytes, including the small compressed J510AP device tree.
func TestMiniFirmwareContract(t *testing.T) {
	if ipswSize != 12558017311 || systemSize != 8724152320 || cryptexSize != 2415919104 || exclaveSize != 553648128 || deviceTreeSize != 60462 || deviceTree != "DeviceTree.j510ap.im4p" {
		t.Fatal("unexpected Mini firmware metadata")
	}
	data, err := os.ReadFile("../../app/src/dev/idroid/panel/Device.java")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"iPad19,1", "24B8156", systemImage, cryptexImage, exclaveImage, deviceTreeDir + deviceTree, strconv.FormatInt(ipswSize, 10), "TABLET_TREE_BYTES = " + strconv.FormatInt(deviceTreeSize, 10) + "L", "60405L, " + strconv.FormatInt(exclaveSize, 10) + "L, " + strconv.FormatInt(cryptexSize, 10) + "L, " + strconv.FormatInt(systemSize, 10) + "L"} {
		if !strings.Contains(string(data), want) {
			t.Errorf("Android firmware metadata missing %q", want)
		}
	}
	f, err := os.Create(filepath.Join(t.TempDir(), "wrong.ipsw"))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if _, err = openLocalIPSW(f, firmwares[tabletDevice]); err == nil || !strings.Contains(err.Error(), "wrong IPSW size") {
		t.Fatal("unexpected IPSW accepted", err)
	}
}
