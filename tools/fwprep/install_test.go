// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"bytes"
	"errors"
	"os"
	"path/filepath"
	"testing"
)

// Exercise the entire extract-only path without an APFS fixture or a guest CPU.
func TestInstallExtractOnly(t *testing.T) {
	old := activePatches
	defer func() { activePatches = old }()
	fw := firmwares[tvDevice]
	var payload []byte
	for _, dir := range []string{"System", "System/Library", "System/Library/Caches", iosCacheDir} {
		payload = append(payload, aaHeader("YAA1", aaUint("TYP", 1, 'D'), aaString("PAT", dir))...)
	}
	payload = append(payload, aaFile("YAA1", iosCacheDir+"/"+arm64eCache, 0o644, make([]byte, 512))...)
	inner := aaFile("AA01", otaDeviceTreeDir+fw.deviceTree, 0o644, tinyTree())
	inner = append(inner, aaFile("AA01", "AssetData/payloadv2/payload.000", 0o644, pbzStored('m', payload, 1024))...)
	inner = append(inner, aaFile("AA01", otaLinks, 0o644, []byte("\n"))...)
	archive := append(aaHeader("AA01", aaUint("YOP", 1, 'E'), aaBlobField("DAT", uint32(len(inner)))), inner...)

	dir, parent := t.TempDir(), t.TempDir()
	root := filepath.Join(parent, "root")
	inputs := map[string][]byte{fw.ota: archive, fw.deviceTree: []byte("original")}
	for name, data := range inputs {
		if err := os.WriteFile(filepath.Join(dir, name), data, 0o600); err != nil {
			t.Fatal(err)
		}
	}
	args := []string{"-extract-only", "-device", tvDevice, "-firmware", dir, "-root", root}
	if err := install(args); err != nil {
		t.Fatal(err)
	}
	if err := install(args); !errors.Is(err, os.ErrExist) {
		t.Fatalf("reusing an existing root: %v", err)
	}
	for _, path := range []string{deviceIdentityRelPath, filepath.Join(registryDir, registryFile)} {
		if data, err := os.ReadFile(filepath.Join(root, path)); err != nil || len(data) == 0 {
			t.Errorf("missing or empty %s: %v", path, err)
		}
	}
	for _, path := range []string{"root/.system-volume", "root/private/var/.data-volume", "disks"} {
		if _, err := os.Lstat(filepath.Join(parent, path)); !os.IsNotExist(err) {
			t.Errorf("unexpected %s: %v", path, err)
		}
	}
	for name, want := range inputs {
		if got, err := os.ReadFile(filepath.Join(dir, name)); err != nil || !bytes.Equal(got, want) {
			t.Errorf("modified input %s: %v", name, err)
		}
	}
}
