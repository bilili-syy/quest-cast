package settings

import (
	"os"
	"path/filepath"
	"testing"
)

func TestSettingsStorePersistenceAndValidation(t *testing.T) {
	dir := t.TempDir()
	st, err := NewStore(dir, "MyStudioPC")
	if err != nil {
		t.Fatalf("NewStore failed: %v", err)
	}

	def := st.Get()
	if def.DeviceName != "MyStudioPC" || def.QualityPreset != Quality1080p30 || def.CodecMode != CodecH264 || def.Language != LangZH || !def.AutoReconnect {
		t.Fatalf("unexpected defaults: %+v", def)
	}

	updated, err := st.Update(func(s *Settings) {
		s.DeviceName = "Living Room PC"
		s.QualityPreset = Quality1080p60
		s.CodecMode = CodecJPEG
		s.AutoReconnect = false
		s.BackgroundResident = false
		s.AutoStart = true
		s.Language = LangEN
		s.UpdateManifestURL = "https://updates.example.com/version.json"
		s.OnboardingCompleted = true
	})
	if err != nil {
		t.Fatalf("Update failed: %v", err)
	}
	if updated.DeviceName != "Living Room PC" || updated.Language != LangEN {
		t.Fatalf("unexpected updated settings: %+v", updated)
	}

	// Reject invalid update manifest URL scheme
	if _, err := st.Update(func(s *Settings) {
		s.UpdateManifestURL = "file:///C:/evil.json"
	}); err == nil {
		t.Fatalf("expected invalid updateManifestUrl scheme to fail")
	}

	// Reload from disk to verify atomic persistence
	st2, err := NewStore(dir, "FallbackPC")
	if err != nil {
		t.Fatalf("reload NewStore failed: %v", err)
	}
	got := st2.Get()
	if got != updated {
		t.Fatalf("reloaded settings mismatch:\n got: %+v\nwant: %+v", got, updated)
	}

	// Corrupted JSON falls back cleanly to defaults
	if err := os.WriteFile(filepath.Join(dir, "settings.json"), []byte("{not-json"), 0o600); err != nil {
		t.Fatalf("write corrupt file: %v", err)
	}
	st3, err := NewStore(dir, "RecoveredPC")
	if err != nil {
		t.Fatalf("corrupted settings should not fail NewStore: %v", err)
	}
	if st3.Get().DeviceName != "RecoveredPC" {
		t.Fatalf("expected fallback default deviceName, got %+v", st3.Get())
	}
}
