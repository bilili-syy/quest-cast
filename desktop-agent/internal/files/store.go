package files

import (
	"crypto/rand"
	"crypto/sha256"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"io"
	"os"
	"path/filepath"
	"sort"
	"strings"
	"sync"
	"time"

	"questcast-desktop/internal/protocol"
)

const (
	// DefaultMaxFileBytes is the default per-file upload limit (4 GiB).
	DefaultMaxFileBytes int64 = 4 << 30
	// DefaultMaxTotalBytes is the default total storage quota across all stored files (8 GiB).
	DefaultMaxTotalBytes int64 = 8 << 30
	indexFileName              = "index.json"
)

var (
	ErrInvalidFileName = errors.New("files: invalid or unsafe file name")
	ErrFileTooLarge    = errors.New("files: file exceeds maximum allowed size")
	ErrQuotaExceeded   = errors.New("files: total storage quota exceeded")
	ErrFileNotFound    = errors.New("files: file not found")
)

var windowsReservedNames = map[string]struct{}{
	"CON": {}, "PRN": {}, "AUX": {}, "NUL": {},
	"COM1": {}, "COM2": {}, "COM3": {}, "COM4": {}, "COM5": {},
	"COM6": {}, "COM7": {}, "COM8": {}, "COM9": {},
	"LPT1": {}, "LPT2": {}, "LPT3": {}, "LPT4": {}, "LPT5": {},
	"LPT6": {}, "LPT7": {}, "LPT8": {}, "LPT9": {},
}

// DefaultDir returns <UserDownloads>/QuestLinkCast-Downloads or falls back to ./downloads.
func DefaultDir() string {
	if home, err := os.UserHomeDir(); err == nil && strings.TrimSpace(home) != "" {
		dl := filepath.Join(home, "Downloads")
		if info, statErr := os.Stat(dl); statErr == nil && info.IsDir() {
			return filepath.Join(dl, "QuestLinkCast-Downloads")
		}
		return filepath.Join(dl, "QuestLinkCast-Downloads")
	}
	return filepath.Join(".", "downloads")
}

// IsAPKFileName reports whether name has a .apk extension (case-insensitive).
func IsAPKFileName(name string) bool {
	return strings.EqualFold(filepath.Ext(strings.TrimSpace(name)), ".apk")
}

// SanitizeFileName strictly validates a single-component file name, blocking path traversal,
// directory separators, null bytes, control characters, invalid Windows characters, and reserved names.
func SanitizeFileName(name string) (string, error) {
	if strings.ContainsRune(name, '\x00') {
		return "", fmt.Errorf("%w: contains null byte", ErrInvalidFileName)
	}
	trimmed := strings.TrimSpace(name)
	if trimmed == "" || len(trimmed) > 255 {
		return "", fmt.Errorf("%w: empty or too long", ErrInvalidFileName)
	}
	if trimmed == "." || trimmed == ".." || strings.Contains(trimmed, "..") {
		return "", fmt.Errorf("%w: path traversal blocked", ErrInvalidFileName)
	}
	if strings.ContainsAny(trimmed, `/\`) {
		return "", fmt.Errorf("%w: path separator blocked", ErrInvalidFileName)
	}
	for _, r := range trimmed {
		if r < 0x20 || r == 0x7f {
			return "", fmt.Errorf("%w: control character blocked", ErrInvalidFileName)
		}
		switch r {
		case '<', '>', ':', '"', '|', '?', '*':
			return "", fmt.Errorf("%w: invalid filename character %q", ErrInvalidFileName, r)
		}
	}
	if strings.HasSuffix(trimmed, ".") {
		return "", fmt.Errorf("%w: trailing dot not permitted", ErrInvalidFileName)
	}

	baseNoExt := trimmed
	if idx := strings.IndexByte(trimmed, '.'); idx >= 0 {
		baseNoExt = trimmed[:idx]
	}
	if _, reserved := windowsReservedNames[strings.ToUpper(baseNoExt)]; reserved {
		return "", fmt.Errorf("%w: reserved device name %q", ErrInvalidFileName, baseNoExt)
	}
	return trimmed, nil
}

type storedRecord struct {
	Entry    protocol.FileTransferEntry `json:"entry"`
	DiskName string                     `json:"diskName"`
}

type indexFile struct {
	Version int            `json:"version"`
	Records []storedRecord `json:"records"`
}

// Store manages streaming LAN file & APK transfers backed by a local directory and index.json.
type Store struct {
	mu            sync.RWMutex
	dir           string
	maxBytes      int64
	maxTotalBytes int64
	records       map[string]storedRecord
}

// NewStore initializes a Store rooted at dir (defaults to DefaultDir()) with DefaultMaxTotalBytes quota.
func NewStore(dir string, maxBytes int64) (*Store, error) {
	return NewStoreWithLimits(dir, maxBytes, DefaultMaxTotalBytes)
}

// NewStoreWithLimits initializes a Store with explicit per-file and total storage quota limits.
func NewStoreWithLimits(dir string, maxFileBytes, maxTotalBytes int64) (*Store, error) {
	if strings.TrimSpace(dir) == "" {
		dir = DefaultDir()
	}
	absDir, err := filepath.Abs(dir)
	if err != nil {
		return nil, err
	}
	if err := os.MkdirAll(absDir, 0o755); err != nil {
		return nil, err
	}
	if maxFileBytes <= 0 {
		maxFileBytes = DefaultMaxFileBytes
	}
	if maxTotalBytes <= 0 {
		maxTotalBytes = DefaultMaxTotalBytes
	}

	s := &Store{
		dir:           absDir,
		maxBytes:      maxFileBytes,
		maxTotalBytes: maxTotalBytes,
		records:       make(map[string]storedRecord),
	}
	if err := s.loadIndex(); err != nil {
		return nil, err
	}
	return s, nil
}

// Dir returns the absolute storage directory path.
func (s *Store) Dir() string {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.dir
}

// SetDir updates the storage directory (creating it if needed) and reloads its file index.
func (s *Store) SetDir(newDir string) error {
	target := strings.TrimSpace(newDir)
	if target == "" {
		target = DefaultDir()
	}
	absDir, err := filepath.Abs(target)
	if err != nil {
		return err
	}
	if err := os.MkdirAll(absDir, 0o755); err != nil {
		return err
	}

	s.mu.Lock()
	defer s.mu.Unlock()
	if absDir == s.dir {
		return nil
	}
	s.dir = absDir
	s.records = make(map[string]storedRecord)
	return s.loadIndexLocked()
}

// TotalBytes returns the total size in bytes of all currently stored files.
func (s *Store) TotalBytes() int64 {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.totalStoredBytesLocked()
}

func (s *Store) totalStoredBytesLocked() int64 {
	var total int64
	for _, rec := range s.records {
		total += rec.Entry.SizeBytes
	}
	return total
}

// SaveStream streams r directly to disk while computing SHA-256 and enforcing per-file and total storage quotas.
func (s *Store) SaveStream(fileName, sourceDevice string, r io.Reader, maxBytes int64) (protocol.FileTransferEntry, error) {
	return s.SaveStreamWithProgress(fileName, sourceDevice, r, -1, maxBytes, nil)
}

// SaveStreamWithProgress streams r to disk using the original sanitized filename (auto-deduplicating
// collisions as "name (1).ext", "name (2).ext", ...) and invokes onProgress throttled (~150ms / 256KB).
func (s *Store) SaveStreamWithProgress(
	fileName, sourceDevice string,
	r io.Reader,
	totalBytes int64,
	maxBytes int64,
	onProgress func(received, total int64),
) (protocol.FileTransferEntry, error) {
	cleanName, err := SanitizeFileName(fileName)
	if err != nil {
		return protocol.FileTransferEntry{}, err
	}
	if r == nil {
		return protocol.FileTransferEntry{}, errors.New("files: nil reader")
	}

	limit := maxBytes
	if limit <= 0 {
		limit = s.maxBytes
	}

	s.mu.RLock()
	dir := s.dir
	used := s.totalStoredBytesLocked()
	s.mu.RUnlock()
	remaining := s.maxTotalBytes - used
	if remaining < 0 {
		remaining = 0
	}

	readLimit := limit
	quotaCapped := false
	if remaining < readLimit {
		readLimit = remaining
		quotaCapped = true
	}

	tmpFile, err := os.CreateTemp(dir, ".upload-*.tmp")
	if err != nil {
		return protocol.FileTransferEntry{}, err
	}
	tmpPath := tmpFile.Name()
	tmpClosed := false
	cleanupTmp := true
	defer func() {
		if cleanupTmp {
			if !tmpClosed {
				_ = tmpFile.Close()
			}
			_ = os.Remove(tmpPath)
		}
	}()

	hasher := sha256.New()
	limited := io.LimitReader(r, readLimit+1)
	buf := make([]byte, 64*1024)
	var written int64
	lastProgressAt := time.Now()
	var lastProgressBytes int64
	const progressInterval = 150 * time.Millisecond
	const progressStepBytes int64 = 256 * 1024

	for {
		n, readErr := limited.Read(buf)
		if n > 0 {
			if _, wErr := tmpFile.Write(buf[:n]); wErr != nil {
				return protocol.FileTransferEntry{}, wErr
			}
			_, _ = hasher.Write(buf[:n])
			written += int64(n)
			if onProgress != nil {
				now := time.Now()
				if now.Sub(lastProgressAt) >= progressInterval || written-lastProgressBytes >= progressStepBytes {
					lastProgressAt = now
					lastProgressBytes = written
					onProgress(written, totalBytes)
				}
			}
		}
		if readErr != nil {
			if errors.Is(readErr, io.EOF) {
				break
			}
			return protocol.FileTransferEntry{}, readErr
		}
	}

	if written > limit {
		return protocol.FileTransferEntry{}, fmt.Errorf("%w: limit is %d bytes", ErrFileTooLarge, limit)
	}
	if quotaCapped && written > remaining {
		return protocol.FileTransferEntry{}, fmt.Errorf("%w: quota is %d bytes", ErrQuotaExceeded, s.maxTotalBytes)
	}
	if err := tmpFile.Close(); err != nil {
		return protocol.FileTransferEntry{}, err
	}
	tmpClosed = true

	fileID := generateFileID()
	shaHex := hex.EncodeToString(hasher.Sum(nil))

	s.mu.Lock()
	if s.dir != dir {
		// Directory changed mid-upload; move into the active store dir cleanly.
		dir = s.dir
	}
	if s.totalStoredBytesLocked()+written > s.maxTotalBytes {
		s.mu.Unlock()
		return protocol.FileTransferEntry{}, fmt.Errorf("%w: quota is %d bytes", ErrQuotaExceeded, s.maxTotalBytes)
	}
	diskName, destPath, err := s.allocateUniqueDiskNameLocked(dir, cleanName)
	if err != nil {
		s.mu.Unlock()
		return protocol.FileTransferEntry{}, err
	}
	if err := os.Rename(tmpPath, destPath); err != nil {
		// Cross-volume fallback if SetDir switched volumes mid-upload.
		if copyErr := copyFileAndRemove(tmpPath, destPath); copyErr != nil {
			s.mu.Unlock()
			return protocol.FileTransferEntry{}, err
		}
	}
	cleanupTmp = false

	entry := protocol.FileTransferEntry{
		FileID:       fileID,
		FileName:     diskName,
		SizeBytes:    written,
		SHA256:       shaHex,
		IsAPK:        IsAPKFileName(diskName),
		SourceDevice: strings.TrimSpace(sourceDevice),
		ReceivedAtMs: time.Now().UnixMilli(),
		SavedPath:    destPath,
	}
	s.records[fileID] = storedRecord{
		Entry:    entry,
		DiskName: diskName,
	}
	saveErr := s.writeIndexLocked()
	if saveErr != nil {
		delete(s.records, fileID)
		_ = os.Remove(destPath)
		s.mu.Unlock()
		return protocol.FileTransferEntry{}, saveErr
	}
	s.mu.Unlock()
	return entry, nil
}

func (s *Store) allocateUniqueDiskNameLocked(dir, cleanName string) (string, string, error) {
	ext := filepath.Ext(cleanName)
	stem := strings.TrimSuffix(cleanName, ext)

	isTaken := func(cand string) bool {
		for _, rec := range s.records {
			if strings.EqualFold(rec.DiskName, cand) {
				return true
			}
		}
		if _, err := os.Stat(filepath.Join(dir, cand)); err == nil {
			return true
		}
		return false
	}

	cand := cleanName
	for n := 1; isTaken(cand); n++ {
		cand = fmt.Sprintf("%s (%d)%s", stem, n, ext)
		if len(cand) > 255 {
			maxStem := 255 - len(ext) - len(fmt.Sprintf(" (%d)", n))
			if maxStem < 1 {
				return "", "", ErrInvalidFileName
			}
			cand = fmt.Sprintf("%s (%d)%s", stem[:maxStem], n, ext)
		}
	}

	destPath, err := safeJoinDir(dir, cand)
	if err != nil {
		return "", "", err
	}
	return cand, destPath, nil
}

func copyFileAndRemove(src, dst string) error {
	in, err := os.Open(src)
	if err != nil {
		return err
	}
	defer in.Close()
	out, err := os.Create(dst)
	if err != nil {
		return err
	}
	if _, err := io.Copy(out, in); err != nil {
		_ = out.Close()
		_ = os.Remove(dst)
		return err
	}
	if err := out.Close(); err != nil {
		_ = os.Remove(dst)
		return err
	}
	_ = in.Close()
	_ = os.Remove(src)
	return nil
}

// List returns all stored file entries sorted newest-first.
func (s *Store) List() []protocol.FileTransferEntry {
	s.mu.RLock()
	out := make([]protocol.FileTransferEntry, 0, len(s.records))
	for _, rec := range s.records {
		entry := rec.Entry
		if entry.SavedPath == "" {
			if fullPath, err := safeJoinDir(s.dir, rec.DiskName); err == nil {
				entry.SavedPath = fullPath
			}
		}
		out = append(out, entry)
	}
	s.mu.RUnlock()

	sort.Slice(out, func(i, j int) bool {
		if out[i].ReceivedAtMs == out[j].ReceivedAtMs {
			return out[i].FileID > out[j].FileID
		}
		return out[i].ReceivedAtMs > out[j].ReceivedAtMs
	})
	return out
}

// Get returns the FileTransferEntry and verified safe on-disk path for fileID.
func (s *Store) Get(fileID string) (protocol.FileTransferEntry, string, bool) {
	id := strings.TrimSpace(fileID)
	if id == "" {
		return protocol.FileTransferEntry{}, "", false
	}

	s.mu.RLock()
	dir := s.dir
	rec, ok := s.records[id]
	s.mu.RUnlock()
	if !ok {
		return protocol.FileTransferEntry{}, "", false
	}

	fullPath, err := safeJoinDir(dir, rec.DiskName)
	if err != nil {
		return protocol.FileTransferEntry{}, "", false
	}
	info, err := os.Stat(fullPath)
	if err != nil || info.IsDir() {
		return protocol.FileTransferEntry{}, "", false
	}
	entry := rec.Entry
	entry.SavedPath = fullPath
	return entry, fullPath, true
}

// Delete removes the file from disk and metadata index.
func (s *Store) Delete(fileID string) error {
	id := strings.TrimSpace(fileID)
	s.mu.Lock()
	defer s.mu.Unlock()

	rec, ok := s.records[id]
	if !ok {
		return ErrFileNotFound
	}
	fullPath, err := safeJoinDir(s.dir, rec.DiskName)
	if err == nil {
		if rmErr := os.Remove(fullPath); rmErr != nil && !errors.Is(rmErr, os.ErrNotExist) {
			return rmErr
		}
	}
	delete(s.records, id)
	return s.writeIndexLocked()
}

func safeJoinDir(dir, name string) (string, error) {
	if _, err := SanitizeFileName(name); err != nil {
		return "", err
	}
	full := filepath.Join(dir, name)
	rel, err := filepath.Rel(dir, full)
	if err != nil || strings.HasPrefix(rel, "..") || filepath.IsAbs(rel) {
		return "", ErrInvalidFileName
	}
	return full, nil
}

func (s *Store) loadIndex() error {
	s.mu.Lock()
	defer s.mu.Unlock()
	return s.loadIndexLocked()
}

func (s *Store) loadIndexLocked() error {
	idxPath := filepath.Join(s.dir, indexFileName)
	data, err := os.ReadFile(idxPath)
	if err != nil {
		if errors.Is(err, os.ErrNotExist) {
			return nil
		}
		return err
	}

	var idx indexFile
	if err := json.Unmarshal(data, &idx); err != nil {
		return fmt.Errorf("files: corrupt index.json: %w", err)
	}

	for _, rec := range idx.Records {
		if rec.Entry.FileID == "" || rec.DiskName == "" {
			continue
		}
		fullPath, err := safeJoinDir(s.dir, rec.DiskName)
		if err != nil {
			continue
		}
		if info, statErr := os.Stat(fullPath); statErr == nil && !info.IsDir() {
			rec.Entry.SavedPath = fullPath
			s.records[rec.Entry.FileID] = rec
		}
	}
	return nil
}

func (s *Store) writeIndexLocked() error {
	idx := indexFile{
		Version: 1,
		Records: make([]storedRecord, 0, len(s.records)),
	}
	for _, rec := range s.records {
		idx.Records = append(idx.Records, rec)
	}
	sort.Slice(idx.Records, func(i, j int) bool {
		return idx.Records[i].Entry.ReceivedAtMs > idx.Records[j].Entry.ReceivedAtMs
	})

	raw, err := json.MarshalIndent(idx, "", "  ")
	if err != nil {
		return err
	}

	tmp, err := os.CreateTemp(s.dir, ".index-*.tmp")
	if err != nil {
		return err
	}
	tmpPath := tmp.Name()
	if _, err := tmp.Write(raw); err != nil {
		_ = tmp.Close()
		_ = os.Remove(tmpPath)
		return err
	}
	if err := tmp.Close(); err != nil {
		_ = os.Remove(tmpPath)
		return err
	}

	idxPath := filepath.Join(s.dir, indexFileName)
	if err := os.Rename(tmpPath, idxPath); err != nil {
		// On Windows, Rename over an existing file can occasionally fail if briefly held; fallback remove+rename.
		_ = os.Remove(idxPath)
		if err2 := os.Rename(tmpPath, idxPath); err2 != nil {
			_ = os.Remove(tmpPath)
			return err2
		}
	}
	return nil
}

func generateFileID() string {
	b := make([]byte, 16) // 128-bit cryptographically random hex ID
	if _, err := rand.Read(b); err != nil {
		panic(fmt.Sprintf("files: crypto/rand failed: %v", err))
	}
	return "f_" + hex.EncodeToString(b)
}
