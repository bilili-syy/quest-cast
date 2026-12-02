package diag

import (
	"fmt"
	"regexp"
	"runtime"
	"sort"
	"strings"
	"sync"
	"time"
)

const DefaultCapacity = 500

var (
	reCastToken    = regexp.MustCompile(`(?i)qc_tok_[A-Za-z0-9_-]+`)
	reDeviceSecret = regexp.MustCompile(`(?i)qc_sec_[A-Za-z0-9_-]+`)
	reAdminCook    = regexp.MustCompile(`(?i)qc_admin=[^;\s"'&]+`)
	reAdminHdr     = regexp.MustCompile(`(?i)(X-Admin-Token\s*[:=]\s*)([^\s,;"']+)`)
	reCastHdr      = regexp.MustCompile(`(?i)(X-Cast-Token\s*[:=]\s*)([^\s,;"']+)`)
	rePinKeyword   = regexp.MustCompile(`(?i)(pin\s*[:=]\s*"?)(\d{6})("?)`)
)

// RedactSecrets strips session tokens, device secrets, admin cookies/headers, and 6-digit PINs from text.
func RedactSecrets(s string) string {
	if s == "" {
		return s
	}
	out := reCastToken.ReplaceAllString(s, "qc_tok_[REDACTED]")
	out = reDeviceSecret.ReplaceAllString(out, "qc_sec_[REDACTED]")
	out = reAdminCook.ReplaceAllString(out, "qc_admin=[REDACTED]")
	out = reAdminHdr.ReplaceAllString(out, "${1}[REDACTED]")
	out = reCastHdr.ReplaceAllString(out, "${1}[REDACTED]")
	out = rePinKeyword.ReplaceAllString(out, "${1}[REDACTED]${3}")
	out = redactStandaloneSixDigitPINs(out)
	return out
}

// redactStandaloneSixDigitPINs replaces any standalone 6-digit decimal sequence
// (bounded on both sides by non-hex-alphanumeric characters or string edges)
// so 6-digit PINs are never leaked while longer timestamps or SHA-256 hex hashes remain intact.
func redactStandaloneSixDigitPINs(s string) string {
	var b strings.Builder
	b.Grow(len(s))
	n := len(s)
	i := 0
	for i < n {
		if isASCIIDigit(s[i]) {
			start := i
			for i < n && isASCIIDigit(s[i]) {
				i++
			}
			runLen := i - start
			prevOK := start == 0 || !isHexOrWordChar(s[start-1])
			nextOK := i == n || !isHexOrWordChar(s[i])
			if runLen == 6 && prevOK && nextOK {
				b.WriteString("[PIN-REDACTED]")
			} else {
				b.WriteString(s[start:i])
			}
			continue
		}
		b.WriteByte(s[i])
		i++
	}
	return b.String()
}

func isASCIIDigit(c byte) bool {
	return c >= '0' && c <= '9'
}

func isHexOrWordChar(c byte) bool {
	return (c >= '0' && c <= '9') ||
		(c >= 'a' && c <= 'z') ||
		(c >= 'A' && c <= 'Z') ||
		c == '_'
}

// Logger is a thread-safe bounded ring buffer capturing redacted diagnostic events.
type Logger struct {
	mu       sync.Mutex
	capacity int
	entries  []string
	next     int
	full     bool
	mirror   func(format string, args ...any)
	nowFn    func() time.Time
}

// NewLogger creates a ring-buffer diagnostic logger (default 500 entries).
func NewLogger(capacity int) *Logger {
	if capacity <= 0 {
		capacity = DefaultCapacity
	}
	return &Logger{
		capacity: capacity,
		entries:  make([]string, capacity),
		nowFn:    time.Now,
	}
}

// SetMirror attaches an optional secondary log sink (such as log.Printf).
func (l *Logger) SetMirror(fn func(format string, args ...any)) {
	l.mu.Lock()
	l.mirror = fn
	l.mu.Unlock()
}

// Logf records a timestamped, secret-redacted diagnostic event.
func (l *Logger) Logf(format string, args ...any) {
	msg := RedactSecrets(fmt.Sprintf(format, args...))
	l.mu.Lock()
	ts := l.nowFn().Format("2006-01-02 15:04:05")
	line := fmt.Sprintf("[%s] %s", ts, msg)
	l.entries[l.next] = line
	l.next = (l.next + 1) % l.capacity
	if l.next == 0 {
		l.full = true
	}
	mirror := l.mirror
	l.mu.Unlock()

	if mirror != nil {
		mirror("%s", msg)
	}
}

// Entries returns a chronological snapshot of stored log lines.
func (l *Logger) Entries() []string {
	l.mu.Lock()
	defer l.mu.Unlock()

	if !l.full {
		out := make([]string, l.next)
		copy(out, l.entries[:l.next])
		return out
	}
	out := make([]string, 0, l.capacity)
	out = append(out, l.entries[l.next:]...)
	out = append(out, l.entries[:l.next]...)
	return out
}

// ExportText renders a diagnostic log report with metadata header and redacted entries.
func (l *Logger) ExportText(meta map[string]string) string {
	entries := l.Entries()
	var b strings.Builder
	b.WriteString("=== QuestLinkCast Desktop Diagnostic Log ===\n")
	b.WriteString(fmt.Sprintf("ExportedAt: %s\n", time.Now().Format(time.RFC3339)))
	b.WriteString(fmt.Sprintf("Platform: %s/%s (%s)\n", runtime.GOOS, runtime.GOARCH, runtime.Version()))
	if len(meta) > 0 {
		keys := make([]string, 0, len(meta))
		for k := range meta {
			keys = append(keys, k)
		}
		sort.Strings(keys)
		for _, k := range keys {
			b.WriteString(fmt.Sprintf("%s: %s\n", RedactSecrets(k), RedactSecrets(meta[k])))
		}
	}
	b.WriteString(fmt.Sprintf("Entries: %d (ring capacity %d)\n", len(entries), l.capacity))
	b.WriteString("--------------------------------------------\n")
	for _, line := range entries {
		b.WriteString(line)
		b.WriteByte('\n')
	}
	return b.String()
}
