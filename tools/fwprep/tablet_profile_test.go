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
// checks uncompressed bytes, including the small compressed J310AP device tree.
func TestMiniFirmwareContract(t *testing.T) {
	if ipswSize != 11076975641 || systemSize != 8053063680 || cryptexSize != 2415919104 || deviceTreeSize != 40079 || deviceTree != "DeviceTree.j310ap.im4p" {
		t.Fatal("unexpected Mini firmware metadata")
	}
	data, err := os.ReadFile("../../app/src/dev/idroid/panel/FirmwareDownload.java")
	if err != nil {
		t.Fatal(err)
	}
	for _, want := range []string{"iPad14,1", "24B156", systemImage, cryptexImage, deviceTreeDir + deviceTree, strconv.FormatInt(ipswSize, 10), "40094L, " + strconv.FormatInt(cryptexSize, 10) + "L, " + strconv.FormatInt(systemSize, 10) + "L"} {
		if !strings.Contains(string(data), want) {
			t.Errorf("Android firmware metadata missing %q", want)
		}
	}
	f, err := os.Create(filepath.Join(t.TempDir(), "wrong.ipsw"))
	if err != nil {
		t.Fatal(err)
	}
	defer f.Close()
	if _, err = openLocalIPSW(f); err == nil || !strings.Contains(err.Error(), "wrong IPSW size") {
		t.Fatal("unexpected IPSW accepted", err)
	}
}
