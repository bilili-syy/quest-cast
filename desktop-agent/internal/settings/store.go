package settings

import (
	"encoding/json"
	"errors"
	"fmt"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"

	"questcast-desktop/internal/buildinfo"
)

const (
	Quality720p30  = "720P_30"
	Quality1080p30 = "1080P_30"
	Quality1080p60 = "1080P_60"

	CodecH264 = "H264"
	CodecJPEG = "JPEG"

	LangZH = "zh"
	LangEN = "en"
)

// Settings holds persisted desktop agent preferences.
type Settings struct {
	DeviceID            string `json:"deviceId,omitempty"`
	DeviceName          string `json:"deviceName"`
	QualityPreset       string `json:"qualityPreset"`
	CodecMode           string `json:"codecMode"`
	AutoReconnect       bool   `json:"autoReconnect"`
	BackgroundResident  bool   `json:"backgroundResident"`
	AutoStart           bool   `json:"autoStart"`
	Language            string `json:"language"`
	UpdateManifestURL   string `json:"updateManifestUrl"`
	DownloadsDir        string `json:"downloadsDir"`
	OnboardingCompleted bool   `json:"onboardingCompleted"`
}

// DefaultSettings returns default desktop settings.
func DefaultSettings(defaultDeviceName string) Settings {
	name := strings.TrimSpace(defaultDeviceName)
	if name == "" {
		name = "QuestLinkCast-PC"
	}
	return Settings{
		DeviceName:          name,
		QualityPreset:       Quality1080p30,
		CodecMode:           CodecH264,
		AutoReconnect:       true,
		BackgroundResident:  true,
		AutoStart:           false,
		Language:            LangZH,
		UpdateManifestURL:   strings.TrimSpace(buildinfo.DefaultUpdateURL),
		OnboardingCompleted: false,
	}
}

// DefaultConfigDir resolves <UserConfigDir>/QuestLinkCast.
func DefaultConfigDir() (string, error) {
	base, err := os.UserConfigDir()
	if err != nil || strings.TrimSpace(base) == "" {
		home, hErr := os.UserHomeDir()
		if hErr != nil {
			return "", fmt.Errorf("resolve config dir: %w", err)
		}
		base = filepath.Join(home, ".config")
	}
	return filepath.Join(base, "QuestLinkCast"), nil
}

// Store manages atomic JSON persistence of Settings.
type Store struct {
	mu          sync.RWMutex
	dir         string
	path        string
	defaultName string
	current     Settings
}

// NewStore opens or initializes settings.json in configDir (or DefaultConfigDir if empty).
func NewStore(configDir, defaultDeviceName string) (*Store, error) {
	dir := strings.TrimSpace(configDir)
	if dir == "" {
		var err error
		dir, err = DefaultConfigDir()
		if err != nil {
			return nil, err
		}
	}
	if err := os.MkdirAll(dir, 0o700); err != nil {
		return nil, fmt.Errorf("create config dir: %w", err)
	}

	def := DefaultSettings(defaultDeviceName)
	st := &Store{
		dir:         dir,
		path:        filepath.Join(dir, "settings.json"),
		defaultName: def.DeviceName,
		current:     def,
	}
	if err := st.loadLocked(); err != nil && !errors.Is(err, os.ErrNotExist) {
		return nil, err
	}
	return st, nil
}

// ConfigDir returns the directory storing settings.json.
func (s *Store) ConfigDir() string {
	return s.dir
}

// Path returns the full path to settings.json.
func (s *Store) Path() string {
	return s.path
}

// Get returns a copy of the current settings.
func (s *Store) Get() Settings {
	s.mu.RLock()
	defer s.mu.RUnlock()
	return s.current
}

// Save validates, normalizes, and atomically writes settings.json.
func (s *Store) Save(next Settings) (Settings, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	normalized, err := normalizeSettings(next, s.defaultName)
	if err != nil {
		return s.current, err
	}
	if err := writeAtomicJSON(s.path, normalized); err != nil {
		return s.current, err
	}
	s.current = normalized
	return s.current, nil
}

// Update mutates a copy of the current settings and persists it atomically.
func (s *Store) Update(mutator func(*Settings)) (Settings, error) {
	s.mu.Lock()
	defer s.mu.Unlock()
	next := s.current
	if mutator != nil {
		mutator(&next)
	}
	normalized, err := normalizeSettings(next, s.defaultName)
	if err != nil {
		return s.current, err
	}
	if err := writeAtomicJSON(s.path, normalized); err != nil {
		return s.current, err
	}
	s.current = normalized
	return s.current, nil
}

func (s *Store) loadLocked() error {
	raw, err := os.ReadFile(s.path)
	if err != nil {
		return err
	}
	loaded := DefaultSettings(s.defaultName)
	if err := json.Unmarshal(raw, &loaded); err != nil {
		// Corrupted settings file: fall back to defaults instead of crashing startup.
		return nil
	}
	normalized, err := normalizeSettings(loaded, s.defaultName)
	if err != nil {
		normalized = DefaultSettings(s.defaultName)
	}
	s.current = normalized
	return nil
}

func normalizeSettings(in Settings, fallbackName string) (Settings, error) {
	out := in
	out.DeviceName = strings.TrimSpace(out.DeviceName)
	if out.DeviceName == "" {
		out.DeviceName = fallbackName
	}
	if len(out.DeviceName) > 64 {
		out.DeviceName = out.DeviceName[:64]
	}

	switch strings.ToUpper(strings.TrimSpace(out.QualityPreset)) {
	case Quality720p30:
		out.QualityPreset = Quality720p30
	case Quality1080p60:
		out.QualityPreset = Quality1080p60
	default:
		out.QualityPreset = Quality1080p30
	}

	switch strings.ToUpper(strings.TrimSpace(out.CodecMode)) {
	case CodecJPEG:
		out.CodecMode = CodecJPEG
	default:
		out.CodecMode = CodecH264
	}

	switch strings.ToLower(strings.TrimSpace(out.Language)) {
	case LangEN:
		out.Language = LangEN
	default:
		out.Language = LangZH
	}

	out.UpdateManifestURL = strings.TrimSpace(out.UpdateManifestURL)
	if out.UpdateManifestURL != "" {
		u, err := url.Parse(out.UpdateManifestURL)
		if err != nil || (u.Scheme != "http" && u.Scheme != "https") || strings.TrimSpace(u.Host) == "" {
			return out, errors.New("updateManifestUrl must be a valid http:// or https:// URL")
		}
	}

	out.DownloadsDir = strings.TrimSpace(out.DownloadsDir)
	return out, nil
}

func writeAtomicJSON(targetPath string, v any) error {
	data, err := json.MarshalIndent(v, "", "  ")
	if err != nil {
		return fmt.Errorf("marshal settings: %w", err)
	}
	data = append(data, '\n')

	dir := filepath.Dir(targetPath)
	tmp, err := os.CreateTemp(dir, "settings-*.tmp")
	if err != nil {
		return fmt.Errorf("create temp settings file: %w", err)
	}
	tmpName := tmp.Name()
	cleanup := true
	defer func() {
		if cleanup {
			_ = os.Remove(tmpName)
		}
	}()

	if _, err := tmp.Write(data); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("write temp settings file: %w", err)
	}
	if err := tmp.Sync(); err != nil {
		_ = tmp.Close()
		return fmt.Errorf("sync temp settings file: %w", err)
	}
	if err := tmp.Close(); err != nil {
		return fmt.Errorf("close temp settings file: %w", err)
	}
	if err := os.Rename(tmpName, targetPath); err != nil {
		// Fallback for filesystems where rename over existing fails.
		_ = os.Remove(targetPath)
		if err2 := os.Rename(tmpName, targetPath); err2 != nil {
			return fmt.Errorf("replace settings file: %w", err2)
		}
	}
	cleanup = false
	return nil
}
