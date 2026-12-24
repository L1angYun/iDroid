// SPDX-License-Identifier: GPL-3.0-or-later

package main

import (
	"archive/zip"
	"bytes"
	"io"
	"slices"
	"testing"
)

func TestDefaultPhoneIPSW(t *testing.T) {
	// D93AP customer erase manifest for 24C101. Check uncompressed member sizes
	// including the DeviceTree, which is slightly larger in the ZIP.
	fw := firmwares[phoneDevice]
	if phoneDevice != "iPhone17,1" || fw.ipswSize != 13080907228 {
		t.Fatalf("unexpected default %s (%d bytes)", phoneDevice, fw.ipswSize)
	}
	want := []ipswMember{
		{"Firmware/all_flash/DeviceTree.d93ap.im4p", 67279, false},
		{"141-82350-115.dmg", 16777216, false},
		{"141-80949-115.dmg.aea", 553648128, true},
		{"141-80797-114.dmg.aea", 2483027968, true},
		{"141-81786-105.dmg.aea", 9126805504, true},
	}
	if got := fw.members(); !slices.Equal(got, want) {
		t.Fatalf("unexpected D93AP members: %v", got)
	}
}

func TestPhoneExclaveOS(t *testing.T) {
	// Ap,ExclaveOS in the V64AP restore manifest, stored for direct reads.
	want := ipswMember{"141-81857-115.dmg.aea", 570425344, true}
	for model, fw := range firmwares {
		if got := slices.Contains(fw.members(), want); got != (model == "iPhone19,3") {
			t.Errorf("%s includes the V64AP ExclaveOS volume: %v", model, got)
		}
	}
}

func TestLocalIPSW(t *testing.T) {
	for _, device := range []string{phoneDevice, proMaxDevice, phoneModel, "Watch7,1", "iPad14,1", macDevice} {
		t.Run(device, func(t *testing.T) { testLocalIPSW(t, firmwares[device].members()) })
	}
}

func testLocalIPSW(t *testing.T, localMembers []ipswMember) {
	for i := range localMembers {
		localMembers[i].size = 3
	}
	build := func(compressed bool, duplicate bool) []byte {
		var b bytes.Buffer
		w := zip.NewWriter(&b)
		for i, m := range localMembers {
			method := uint16(zip.Store)
			if i == 0 || compressed {
				method = zip.Deflate
			}
			f, e := w.CreateHeader(&zip.FileHeader{Name: m.name, Method: method})
			if e != nil {
				t.Fatal(e)
			}
			f.Write([]byte("abc"))
		}
		if duplicate {
			f, _ := w.Create(localMembers[0].name)
			f.Write([]byte("abc"))
		}
		if e := w.Close(); e != nil {
			t.Fatal(e)
		}
		return b.Bytes()
	}
	raw := build(false, false)
	a, e := parseLocalIPSW(bytes.NewReader(raw), int64(len(raw)), localMembers)
	if e != nil {
		t.Fatal(e)
	}
	tree, e := a.tree()
	if e != nil || string(tree) != "abc" {
		t.Fatal(tree, e)
	}
	r, n, e := a.section(localMembers[1].name)
	if e != nil || n != 3 {
		t.Fatal(n, e)
	}
	b := make([]byte, 3)
	if _, e = r.ReadAt(b, 0); e != nil || string(b) != "abc" {
		t.Fatal(b, e)
	}
	if _, e = r.ReadAt(b, 3); e != io.EOF {
		t.Fatal(e)
	}
	// Corrupt the device tree CRC in the central directory, not an AEA member:
	// AEA integrity is checked by the decryptor during installation.
	a.members[localMembers[0].name].CRC32 ^= 1
	if _, e = a.tree(); e == nil {
		t.Fatal("device tree CRC corruption accepted")
	}
	for _, bad := range [][]byte{build(true, false), build(false, true)} {
		if _, e = parseLocalIPSW(bytes.NewReader(bad), int64(len(bad)), localMembers); e == nil {
			t.Fatal("invalid archive accepted")
		}
	}
}
