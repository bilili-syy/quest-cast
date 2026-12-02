package files

import (
	"bytes"
	"crypto/sha256"
	"encoding/hex"
	"errors"
	"os"
	"path/filepath"
	"strings"
	"testing"
)

func TestSanitizeFileNameBlocksTraversalAndInvalidChars(t *testing.T) {
	badNames := []string{
		"",
		"   ",
		".",
		"..",
		"../../evil.exe",
		`..\..\windows\system32\cmd.exe`,
		"dir/file.apk",
		`dir\file.apk`,
		"foo..bar.txt",
		"null\x00byte.apk",
		"bad<name>.txt",
		"bad:name.txt",
		"bad|name.txt",
		"bad?name.txt",
		"bad*name.txt",
		"trailing.",
		"CON",
		"nul.apk",
		"COM1.txt",
		strings.Repeat("a", 256),
	}
	for _, name := range badNames {
		if got, err := SanitizeFileName(name); err == nil {
			t.Fatalf("expected SanitizeFileName(%q) to fail, got %q", name, got)
		}
	}

	goodNames := []struct {
		in    string
		isAPK bool
	}{
		{"BeatSaber_Mod.apk", true},
		{"QuestApp.APK", true},
		{"演示视频 2026.mp4", false},
		{"notes-v1.2_final.pdf", false},
	}
	for _, tc := range goodNames {
		clean, err := SanitizeFileName(tc.in)
		if err != nil {
			t.Fatalf("expected SanitizeFileName(%q) to succeed, got %v", tc.in, err)
		}
		if clean != tc.in {
			t.Fatalf("SanitizeFileName(%q) = %q, want %q", tc.in, clean, tc.in)
		}
		if gotAPK := IsAPKFileName(clean); gotAPK != tc.isAPK {
			t.Fatalf("IsAPKFileName(%q) = %v, want %v", clean, gotAPK, tc.isAPK)
		}
	}
}

func TestStoreSaveListGetDeleteAndPersistence(t *testing.T) {
	dir := t.TempDir()
	store, err := NewStore(dir, 1024*1024)
	if err != nil {
		t.Fatalf("NewStore failed: %v", err)
	}

	payload := []byte("QuestLinkCast APK binary payload test 0123456789")
	wantHash := sha256.Sum256(payload)
	wantHashHex := hex.EncodeToString(wantHash[:])

	entry, err := store.SaveStream("BeatSaber_Mod.APK", "Test PC", bytes.NewReader(payload), 0)
	if err != nil {
		t.Fatalf("SaveStream failed: %v", err)
	}
	if entry.FileID == "" || entry.FileName != "BeatSaber_Mod.APK" || !entry.IsAPK {
		t.Fatalf("unexpected entry: %+v", entry)
	}
	if entry.SizeBytes != int64(len(payload)) {
		t.Fatalf("size = %d, want %d", entry.SizeBytes, len(payload))
	}
	if entry.SHA256 != wantHashHex {
		t.Fatalf("sha256 = %s, want %s", entry.SHA256, wantHashHex)
	}
	if entry.SourceDevice != "Test PC" {
		t.Fatalf("sourceDevice = %q, want Test PC", entry.SourceDevice)
	}

	// Verify List returns the entry
	list := store.List()
	if len(list) != 1 || list[0].FileID != entry.FileID {
		t.Fatalf("List mismatch: %+v", list)
	}

	// Verify Get returns verified path inside dir with exact content
	gotEntry, diskPath, ok := store.Get(entry.FileID)
	if !ok || gotEntry.FileID != entry.FileID {
		t.Fatalf("Get failed: ok=%v entry=%+v", ok, gotEntry)
	}
	if !strings.HasPrefix(diskPath, dir) {
		t.Fatalf("diskPath %q escaped store dir %q", diskPath, dir)
	}
	diskBytes, err := os.ReadFile(diskPath)
	if err != nil || !bytes.Equal(diskBytes, payload) {
		t.Fatalf("disk content mismatch: err=%v len=%d", err, len(diskBytes))
	}

	// Persistence reload: a brand new Store pointing at the same dir loads index.json
	reloaded, err := NewStore(dir, 1024*1024)
	if err != nil {
		t.Fatalf("reload NewStore failed: %v", err)
	}
	reloadedList := reloaded.List()
	if len(reloadedList) != 1 || reloadedList[0].SHA256 != wantHashHex || !reloadedList[0].IsAPK {
		t.Fatalf("reloaded List mismatch: %+v", reloadedList)
	}

	// Delete removes disk file and index entry
	if err := reloaded.Delete(entry.FileID); err != nil {
		t.Fatalf("Delete failed: %v", err)
	}
	if _, err := os.Stat(diskPath); !errors.Is(err, os.ErrNotExist) {
		t.Fatalf("expected disk file removed, stat err=%v", err)
	}
	if len(reloaded.List()) != 0 {
		t.Fatalf("expected empty list after delete, got %+v", reloaded.List())
	}
	if err := reloaded.Delete(entry.FileID); !errors.Is(err, ErrFileNotFound) {
		t.Fatalf("expected ErrFileNotFound on second delete, got %v", err)
	}

	// Confirm deletion persisted across reload
	reloaded2, err := NewStore(dir, 1024*1024)
	if err != nil {
		t.Fatalf("second reload failed: %v", err)
	}
	if len(reloaded2.List()) != 0 {
		t.Fatalf("expected empty list after reload, got %+v", reloaded2.List())
	}
}

func TestStoreMaxSizeEnforcementAndCleanup(t *testing.T) {
	dir := t.TempDir()
	store, err := NewStore(dir, 16)
	if err != nil {
		t.Fatalf("NewStore failed: %v", err)
	}

	_, err = store.SaveStream("too-big.bin", "Phone", bytes.NewReader(make([]byte, 32)), 16)
	if !errors.Is(err, ErrFileTooLarge) {
		t.Fatalf("expected ErrFileTooLarge, got %v", err)
	}
	if len(store.List()) != 0 {
		t.Fatalf("oversized upload should not be listed")
	}

	// Verify no leftover .tmp files remain in dir
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir failed: %v", err)
	}
	for _, e := range entries {
		if filepath.Ext(e.Name()) == ".tmp" {
			t.Fatalf("leftover temp file not cleaned up: %s", e.Name())
		}
	}

	// Exact boundary size succeeds
	exact := bytes.Repeat([]byte("A"), 16)
	entry, err := store.SaveStream("exact.bin", "Phone", bytes.NewReader(exact), 16)
	if err != nil {
		t.Fatalf("expected exact-limit upload to succeed, got %v", err)
	}
	if entry.SizeBytes != 16 || entry.IsAPK {
		t.Fatalf("unexpected exact entry: %+v", entry)
	}
}

func TestStoreTotalStorageQuotaAndUnique128BitIDs(t *testing.T) {
	dir := t.TempDir()
	// Per-file limit 100B, total storage quota 150B
	store, err := NewStoreWithLimits(dir, 100, 150)
	if err != nil {
		t.Fatalf("NewStoreWithLimits failed: %v", err)
	}

	e1, err := store.SaveStream("part1.bin", "Quest", bytes.NewReader(bytes.Repeat([]byte("1"), 80)), 0)
	if err != nil {
		t.Fatalf("first upload failed: %v", err)
	}
	if store.TotalBytes() != 80 {
		t.Fatalf("TotalBytes = %d, want 80", store.TotalBytes())
	}

	// Verify 128-bit hex FileID format: "f_" + 32 hex chars
	if !strings.HasPrefix(e1.FileID, "f_") || len(e1.FileID) != 34 {
		t.Fatalf("expected 128-bit hex fileId (len 34), got %q (len %d)", e1.FileID, len(e1.FileID))
	}
	if _, err := hex.DecodeString(strings.TrimPrefix(e1.FileID, "f_")); err != nil {
		t.Fatalf("fileId hex suffix invalid: %q (%v)", e1.FileID, err)
	}

	// Second 80B upload exceeds 150B total quota (even though <= 100B per-file limit)
	if _, err := store.SaveStream("part2.bin", "Quest", bytes.NewReader(bytes.Repeat([]byte("2"), 80)), 0); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("expected ErrQuotaExceeded, got %v", err)
	}
	if store.TotalBytes() != 80 {
		t.Fatalf("TotalBytes after rejected upload = %d, want 80", store.TotalBytes())
	}

	// Verify no leftover .tmp files
	entries, err := os.ReadDir(dir)
	if err != nil {
		t.Fatalf("ReadDir failed: %v", err)
	}
	for _, de := range entries {
		if filepath.Ext(de.Name()) == ".tmp" {
			t.Fatalf("leftover temp file after quota rejection: %s", de.Name())
		}
	}

	// 70B upload fits exactly into remaining quota (80 + 70 == 150)
	e2, err := store.SaveStream("part2-fit.bin", "Quest", bytes.NewReader(bytes.Repeat([]byte("3"), 70)), 0)
	if err != nil {
		t.Fatalf("expected 70B upload to fit quota, got %v", err)
	}
	if store.TotalBytes() != 150 {
		t.Fatalf("TotalBytes = %d, want 150", store.TotalBytes())
	}

	// Any further non-empty upload fails with ErrQuotaExceeded
	if _, err := store.SaveStream("one-more.bin", "Quest", bytes.NewReader([]byte("x")), 0); !errors.Is(err, ErrQuotaExceeded) {
		t.Fatalf("expected ErrQuotaExceeded when full, got %v", err)
	}

	// Deleting e1 frees 80B so an 80B upload succeeds again
	if err := store.Delete(e1.FileID); err != nil {
		t.Fatalf("Delete(e1) failed: %v", err)
	}
	if store.TotalBytes() != 70 {
		t.Fatalf("TotalBytes after delete = %d, want 70", store.TotalBytes())
	}
	e3, err := store.SaveStream("part3.bin", "Quest", bytes.NewReader(bytes.Repeat([]byte("4"), 80)), 0)
	if err != nil {
		t.Fatalf("expected upload after delete to succeed, got %v", err)
	}
	if e3.FileID == e1.FileID || e3.FileID == e2.FileID {
		t.Fatalf("expected unique 128-bit IDs, got duplicate %q", e3.FileID)
	}

	// Rapid uniqueness check across 64 generated IDs
	seen := make(map[string]struct{}, 64)
	for i := 0; i < 64; i++ {
		id := generateFileID()
		if len(id) != 34 {
			t.Fatalf("unexpected fileId length %d: %q", len(id), id)
		}
		if _, dup := seen[id]; dup {
			t.Fatalf("duplicate generated fileId: %q", id)
		}
		seen[id] = struct{}{}
	}
}

func TestOriginalFilenameDeduplicationProgressAndSetDir(t *testing.T) {
	dir1 := t.TempDir()
	store, err := NewStore(dir1, 4*1024*1024)
	if err != nil {
		t.Fatalf("NewStore failed: %v", err)
	}

	// 1. First upload saved with exact original filename (NO f_<id>_ prefix!) and SavedPath populated
	e1, err := store.SaveStream("video.mp4", "Phone", bytes.NewReader([]byte("first")), 0)
	if err != nil {
		t.Fatalf("first upload failed: %v", err)
	}
	wantPath1 := filepath.Join(dir1, "video.mp4")
	if e1.FileName != "video.mp4" || e1.SavedPath != wantPath1 {
		t.Fatalf("expected original filename & SavedPath=%q, got name=%q path=%q", wantPath1, e1.FileName, e1.SavedPath)
	}
	if _, statErr := os.Stat(wantPath1); statErr != nil {
		t.Fatalf("expected file at %q, stat err=%v", wantPath1, statErr)
	}

	// 2. Duplicate uploads auto-deduplicate to "video (1).mp4" and "video (2).mp4"
	e2, err := store.SaveStream("video.mp4", "Phone", bytes.NewReader([]byte("second")), 0)
	if err != nil {
		t.Fatalf("second upload failed: %v", err)
	}
	if e2.FileName != "video (1).mp4" || e2.SavedPath != filepath.Join(dir1, "video (1).mp4") {
		t.Fatalf("expected deduplicated video (1).mp4, got name=%q path=%q", e2.FileName, e2.SavedPath)
	}

	e3, err := store.SaveStream("video.mp4", "Phone", bytes.NewReader([]byte("third")), 0)
	if err != nil {
		t.Fatalf("third upload failed: %v", err)
	}
	if e3.FileName != "video (2).mp4" || e3.SavedPath != filepath.Join(dir1, "video (2).mp4") {
		t.Fatalf("expected deduplicated video (2).mp4, got name=%q path=%q", e3.FileName, e3.SavedPath)
	}

	// 3. SaveStreamWithProgress invokes progress callback for >256KB payload
	bigPayload := bytes.Repeat([]byte("Z"), 600*1024)
	progressCalls := 0
	var lastReceived int64
	_, err = store.SaveStreamWithProgress("big.bin", "Phone", bytes.NewReader(bigPayload), int64(len(bigPayload)), 0, func(received, total int64) {
		progressCalls++
		lastReceived = received
	})
	if err != nil {
		t.Fatalf("SaveStreamWithProgress failed: %v", err)
	}
	if progressCalls == 0 || lastReceived == 0 {
		t.Fatalf("expected progress callbacks for 600KB upload, got calls=%d lastReceived=%d", progressCalls, lastReceived)
	}

	// 4. SetDir switches storage directory cleanly
	dir2 := t.TempDir()
	if err := store.SetDir(dir2); err != nil {
		t.Fatalf("SetDir failed: %v", err)
	}
	if store.Dir() != dir2 {
		t.Fatalf("Dir() = %q, want %q", store.Dir(), dir2)
	}
	if len(store.List()) != 0 {
		t.Fatalf("expected empty list in fresh dir2, got %d", len(store.List()))
	}
	e4, err := store.SaveStream("video.mp4", "Phone", bytes.NewReader([]byte("in-dir2")), 0)
	if err != nil {
		t.Fatalf("upload in dir2 failed: %v", err)
	}
	if e4.SavedPath != filepath.Join(dir2, "video.mp4") {
		t.Fatalf("expected saved in dir2, got %q", e4.SavedPath)
	}
}
