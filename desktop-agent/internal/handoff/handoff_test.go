package handoff

import (
	"errors"
	"fmt"
	"testing"

	"questcast-desktop/internal/protocol"
)

func TestValidateURLSecurity(t *testing.T) {
	validURLs := []string{
		"https://www.bilibili.com/video/BV1xx411c7mD?p=1&t=30",
		"http://192.168.1.50:18765/",
		"https://github.com/openai",
	}
	for _, raw := range validURLs {
		if _, err := ValidateURL(raw); err != nil {
			t.Fatalf("expected valid URL %q to pass, got %v", raw, err)
		}
	}

	blockedURLs := []string{
		"",
		"   ",
		"javascript:alert(1)",
		"file:///C:/Windows/System32/calc.exe",
		"cmd://calc.exe",
		"ms-msdt:/id PCWDiagnostic",
		"data:text/html,<script>alert(1)</script>",
		"https://example.com/foo\" && calc.exe",
		"https://example.com/foo;calc.exe",
		"https://example.com/foo|calc.exe",
		"https://example.com/foo`whoami`",
		"https://example.com/foo\r\ncalc.exe",
		"https://example.com/path with space",
		"http:///missing-host",
	}
	for _, raw := range blockedURLs {
		if _, err := ValidateURL(raw); err == nil {
			t.Fatalf("expected dangerous/invalid URL %q to be rejected", raw)
		}
	}
}

func TestHandoffManagerOperationsAndRingBuffer(t *testing.T) {
	var opened []string
	mockOpener := func(u string) error {
		opened = append(opened, u)
		return nil
	}
	clip := NewMemoryClipboard()
	mgr := NewManager(mockOpener, clip)

	// Open valid URL
	ev, err := mgr.OpenURL(protocol.HandoffOpenUrlPayload{
		URL:   "https://www.bilibili.com",
		Title: "B站",
	}, "Quest 3")
	if err != nil || !ev.OK {
		t.Fatalf("OpenURL failed: err=%v ev=%+v", err, ev)
	}
	if len(opened) != 1 || opened[0] != "https://www.bilibili.com" {
		t.Fatalf("unexpected opened URLs: %+v", opened)
	}

	// Reject dangerous URL
	if _, err := mgr.OpenURL(protocol.HandoffOpenUrlPayload{URL: "file:///etc/passwd"}, "Quest 3"); !errors.Is(err, ErrInvalidURL) {
		t.Fatalf("expected ErrInvalidURL, got %v", err)
	}

	// Launch curated app
	apps := mgr.Apps()
	if len(apps) == 0 {
		t.Fatalf("expected non-empty default PC apps catalog")
	}
	if _, err := mgr.LaunchApp(protocol.HandoffLaunchAppPayload{PackageName: apps[0].PackageName}, "Phone"); err != nil {
		t.Fatalf("LaunchApp failed: %v", err)
	}
	if _, err := mgr.LaunchApp(protocol.HandoffLaunchAppPayload{PackageName: "evil.nonexistent"}, "Phone"); !errors.Is(err, ErrUnknownApp) {
		t.Fatalf("expected ErrUnknownApp, got %v", err)
	}

	// Clipboard sync
	if _, err := mgr.SetClipboard(protocol.HandoffClipboardPayload{Text: "你好 Quest 3", SourceDevice: "Quest 3"}); err != nil {
		t.Fatalf("SetClipboard failed: %v", err)
	}
	txt, src := mgr.GetClipboard()
	if txt != "你好 Quest 3" || src != "Quest 3" {
		t.Fatalf("GetClipboard = (%q, %q), want (%q, %q)", txt, src, "你好 Quest 3", "Quest 3")
	}

	// Ring buffer wrap-around (exceed DefaultHistorySize = 50)
	for i := 0; i < DefaultHistorySize+15; i++ {
		_, _ = mgr.SetClipboard(protocol.HandoffClipboardPayload{
			Text:         fmt.Sprintf("item-%d", i),
			SourceDevice: "tester",
		})
	}
	hist := mgr.History()
	if len(hist) != DefaultHistorySize {
		t.Fatalf("expected history capped at %d, got %d", DefaultHistorySize, len(hist))
	}
	if hist[0].Summary != fmt.Sprintf("item-%d", DefaultHistorySize+14) {
		t.Fatalf("expected newest item first, got %q", hist[0].Summary)
	}
	if hist[0].ID <= hist[len(hist)-1].ID {
		t.Fatalf("expected descending event IDs in history")
	}
}
