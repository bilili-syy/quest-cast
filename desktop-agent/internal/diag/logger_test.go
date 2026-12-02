package diag

import (
	"fmt"
	"strings"
	"sync"
	"testing"
)

func TestLoggerRingBufferAndSecretRedaction(t *testing.T) {
	lg := NewLogger(5)
	for i := 1; i <= 8; i++ {
		lg.Logf("event-%d", i)
	}
	entries := lg.Entries()
	if len(entries) != 5 {
		t.Fatalf("expected 5 ring entries, got %d", len(entries))
	}
	if !strings.Contains(entries[0], "event-4") || !strings.Contains(entries[4], "event-8") {
		t.Fatalf("expected oldest entries overwritten (event-4..event-8), got %v", entries)
	}

	lg2 := NewLogger(50)
	lg2.Logf("auth token=qc_tok_abcdef1234567890 secret=qc_sec_deadbeef99887766 cookie=qc_admin=supersecret999 pin=482910 code 739104 port=18765 sha=a1b2c3d4e5f61234567890")
	exported := lg2.ExportText(map[string]string{
		"Version": "1.0.0",
		"Note":    "leaked qc_tok_9999999 and qc_sec_secretval123 and qc_admin=xyz123 and pin 551122",
	})

	for _, forbidden := range []string{"abcdef1234567890", "deadbeef99887766", "secretval123", "supersecret999", "482910", "739104", "9999999", "xyz123", "551122"} {
		if strings.Contains(exported, forbidden) {
			t.Fatalf("exported log leaked secret %q:\n%s", forbidden, exported)
		}
	}
	if !strings.Contains(exported, "port=18765") {
		t.Fatalf("expected 5-digit port to remain unredacted:\n%s", exported)
	}
	if !strings.Contains(exported, "sha=a1b2c3d4e5f61234567890") {
		t.Fatalf("expected hex hash to remain unredacted:\n%s", exported)
	}
}

func TestLoggerConcurrency(t *testing.T) {
	lg := NewLogger(500)
	var wg sync.WaitGroup
	for g := 0; g < 8; g++ {
		wg.Add(1)
		go func(id int) {
			defer wg.Done()
			for i := 0; i < 100; i++ {
				lg.Logf("worker-%d iter=%d token=qc_tok_%d_%d", id, i, id, i)
			}
		}(g)
	}
	wg.Wait()
	entries := lg.Entries()
	if len(entries) != 500 {
		t.Fatalf("expected capped 500 entries, got %d", len(entries))
	}
	txt := lg.ExportText(map[string]string{"Test": fmt.Sprintf("%d", len(entries))})
	if !strings.Contains(txt, "qc_tok_[REDACTED]") {
		t.Fatalf("expected redacted tokens in concurrent export")
	}
}
