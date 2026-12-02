package handoff

import (
	"errors"
	"fmt"
	"net/url"
	"os/exec"
	"runtime"
	"strings"
	"sync"
	"sync/atomic"
	"time"
	"unicode"

	"questcast-desktop/internal/protocol"
)

const DefaultHistorySize = 50

var (
	ErrInvalidURL      = errors.New("handoff: invalid or disallowed URL (only http/https permitted)")
	ErrUnknownApp      = errors.New("handoff: requested app not found in catalog")
	ErrEmptyClipboard  = errors.New("handoff: clipboard text is empty")
)

// URLOpener launches a validated http/https URL in the OS default browser.
type URLOpener func(targetURL string) error

// ClipboardProvider abstracts reading/writing system clipboard text.
type ClipboardProvider interface {
	Read() (string, error)
	Write(text string) error
}

// Event records a completed or failed handoff operation.
type Event struct {
	ID                   uint64 `json:"id"`
	Type                 string `json:"type"`
	Summary              string `json:"summary"`
	SourceDevice         string `json:"sourceDevice,omitempty"`
	TimestampMs          int64  `json:"timestampMs"`
	OK                   bool   `json:"ok"`
	Error                string `json:"error,omitempty"`
	RequestedDisplayMode string `json:"requestedDisplayMode,omitempty"`
	EffectiveDisplayMode string `json:"effectiveDisplayMode,omitempty"`
}

// Manager handles URL validation & opening, clipboard synchronization,
// curated PC quick-launch app catalog, and a bounded handoff history ring buffer.
type Manager struct {
	mu           sync.RWMutex
	opener       URLOpener
	clipboard    ClipboardProvider
	lastClipText string
	lastClipSrc  string
	apps         []protocol.AppEntry

	history     []Event
	historyHead int
	historyFull bool
	historyCap  int
	eventSeq    atomic.Uint64
}

// NewManager creates a Manager with OS-default URL opener, OS clipboard sync, and curated PC apps.
func NewManager(opener URLOpener, clipboard ClipboardProvider) *Manager {
	if opener == nil {
		opener = DefaultURLOpener
	}
	if clipboard == nil {
		clipboard = newPlatformClipboard()
	}
	return &Manager{
		opener:     opener,
		clipboard:  clipboard,
		apps:       defaultPCApps(),
		history:    make([]Event, DefaultHistorySize),
		historyCap: DefaultHistorySize,
	}
}

func defaultPCApps() []protocol.AppEntry {
	return []protocol.AppEntry{
		{PackageName: "web.bilibili", AppName: "哔哩哔哩 Bilibili", Category: "视频", URL: "https://www.bilibili.com", Icon: "📺"},
		{PackageName: "web.youtube", AppName: "YouTube", Category: "视频", URL: "https://www.youtube.com", Icon: "▶️"},
		{PackageName: "web.douyin", AppName: "抖音网页版", Category: "视频", URL: "https://www.douyin.com", Icon: "🎬"},
		{PackageName: "web.netflix", AppName: "Netflix", Category: "影视", URL: "https://www.netflix.com", Icon: "🍿"},
		{PackageName: "web.github", AppName: "GitHub", Category: "开发", URL: "https://github.com", Icon: "💻"},
		{PackageName: "web.excalidraw", AppName: "Excalidraw 白板", Category: "协作", URL: "https://excalidraw.com", Icon: "🎨"},
		{PackageName: "web.notion", AppName: "Notion 笔记", Category: "效率", URL: "https://www.notion.so", Icon: "📝"},
		{PackageName: "web.music163", AppName: "网易云音乐", Category: "音乐", URL: "https://music.163.com", Icon: "🎵"},
	}
}

// ValidateURL strictly allows only well-formed http:// and https:// URLs and blocks injection characters.
func ValidateURL(raw string) (*url.URL, error) {
	s := strings.TrimSpace(raw)
	if s == "" || len(s) > 4096 {
		return nil, ErrInvalidURL
	}
	for _, r := range s {
		if unicode.IsControl(r) || unicode.IsSpace(r) {
			return nil, ErrInvalidURL
		}
		switch r {
		case '"', '\'', '`', '<', '>', '|', ';', '\\':
			return nil, ErrInvalidURL
		}
	}

	u, err := url.Parse(s)
	if err != nil {
		return nil, fmt.Errorf("%w: %v", ErrInvalidURL, err)
	}
	scheme := strings.ToLower(u.Scheme)
	if scheme != "http" && scheme != "https" {
		return nil, fmt.Errorf("%w: scheme %q not allowed", ErrInvalidURL, u.Scheme)
	}
	if u.Host == "" || u.Hostname() == "" {
		return nil, fmt.Errorf("%w: missing host", ErrInvalidURL)
	}
	return u, nil
}

// DefaultURLOpener launches a validated URL using the host OS browser launcher without invoking a shell.
func DefaultURLOpener(targetURL string) error {
	u, err := ValidateURL(targetURL)
	if err != nil {
		return err
	}
	clean := u.String()

	var cmd *exec.Cmd
	switch runtime.GOOS {
	case "windows":
		cmd = exec.Command("rundll32", "url.dll,FileProtocolHandler", clean)
	case "darwin":
		cmd = exec.Command("open", clean)
	default:
		cmd = exec.Command("xdg-open", clean)
	}
	return cmd.Start()
}

// Apps returns a copy of the curated quick-launch app catalog.
func (m *Manager) Apps() []protocol.AppEntry {
	m.mu.RLock()
	defer m.mu.RUnlock()
	out := make([]protocol.AppEntry, len(m.apps))
	copy(out, m.apps)
	return out
}

// OpenURL validates and opens a URL in the host browser, recording a history event.
func (m *Manager) OpenURL(payload protocol.HandoffOpenUrlPayload, sourceDevice string) (Event, error) {
	u, err := ValidateURL(payload.URL)
	if err != nil {
		ev := m.recordEvent(protocol.MsgHandoffOpenURL, payload.URL, sourceDevice, err)
		return ev, err
	}
	err = m.opener(u.String())
	summary := u.String()
	if payload.Title != "" {
		summary = payload.Title + " (" + u.String() + ")"
	}
	ev := m.recordEvent(protocol.MsgHandoffOpenURL, summary, sourceDevice, err)
	return ev, err
}

// LaunchApp looks up a whitelisted catalog entry by packageName and launches its safe URL.
func (m *Manager) LaunchApp(payload protocol.HandoffLaunchAppPayload, sourceDevice string) (Event, error) {
	requestedMode := strings.ToUpper(strings.TrimSpace(payload.DisplayMode))
	if requestedMode == "" {
		requestedMode = protocol.DisplayModeMirror
	}
	effectiveMode := protocol.DisplayModeMirror

	pkg := strings.TrimSpace(payload.PackageName)
	var found *protocol.AppEntry
	m.mu.RLock()
	for i := range m.apps {
		if m.apps[i].PackageName == pkg {
			entry := m.apps[i]
			found = &entry
			break
		}
	}
	m.mu.RUnlock()

	if found == nil {
		err := fmt.Errorf("%w: %s", ErrUnknownApp, pkg)
		ev := m.recordEvent(protocol.MsgHandoffLaunchApp, pkg, sourceDevice, err)
		ev.RequestedDisplayMode = requestedMode
		ev.EffectiveDisplayMode = effectiveMode
		return ev, err
	}

	u, err := ValidateURL(found.URL)
	if err != nil {
		ev := m.recordEvent(protocol.MsgHandoffLaunchApp, found.AppName, sourceDevice, err)
		ev.RequestedDisplayMode = requestedMode
		ev.EffectiveDisplayMode = effectiveMode
		return ev, err
	}
	err = m.opener(u.String())
	ev := m.recordEvent(protocol.MsgHandoffLaunchApp, found.AppName, sourceDevice, err)
	ev.RequestedDisplayMode = requestedMode
	ev.EffectiveDisplayMode = effectiveMode
	return ev, err
}

// SetClipboard writes text to the in-memory store and attempts OS clipboard synchronization.
func (m *Manager) SetClipboard(payload protocol.HandoffClipboardPayload) (Event, error) {
	if payload.Text == "" {
		ev := m.recordEvent(protocol.MsgHandoffClipboard, "(empty)", payload.SourceDevice, ErrEmptyClipboard)
		return ev, ErrEmptyClipboard
	}
	if len(payload.Text) > 256*1024 {
		err := errors.New("handoff: clipboard payload exceeds 256KB limit")
		ev := m.recordEvent(protocol.MsgHandoffClipboard, "(oversized)", payload.SourceDevice, err)
		return ev, err
	}

	m.mu.Lock()
	m.lastClipText = payload.Text
	m.lastClipSrc = payload.SourceDevice
	m.mu.Unlock()

	err := m.clipboard.Write(payload.Text)
	preview := payload.Text
	if len([]rune(preview)) > 48 {
		preview = string([]rune(preview)[:48]) + "…"
	}
	ev := m.recordEvent(protocol.MsgHandoffClipboard, preview, payload.SourceDevice, err)
	return ev, err
}

// GetClipboard returns the current OS clipboard text (falling back to last synced in-memory text).
func (m *Manager) GetClipboard() (text string, source string) {
	if osText, err := m.clipboard.Read(); err == nil && osText != "" {
		m.mu.RLock()
		src := m.lastClipSrc
		if osText != m.lastClipText {
			src = "local-os"
		}
		m.mu.RUnlock()
		return osText, src
	}
	m.mu.RLock()
	defer m.mu.RUnlock()
	return m.lastClipText, m.lastClipSrc
}

func (m *Manager) recordEvent(evType, summary, sourceDevice string, err error) Event {
	ev := Event{
		ID:           m.eventSeq.Add(1),
		Type:         evType,
		Summary:      summary,
		SourceDevice: sourceDevice,
		TimestampMs:  time.Now().UnixMilli(),
		OK:           err == nil,
	}
	if err != nil {
		ev.Error = err.Error()
	}

	m.mu.Lock()
	m.history[m.historyHead] = ev
	m.historyHead = (m.historyHead + 1) % m.historyCap
	if m.historyHead == 0 {
		m.historyFull = true
	}
	m.mu.Unlock()
	return ev
}

// History returns recent handoff events in reverse chronological order (newest first).
func (m *Manager) History() []Event {
	m.mu.RLock()
	defer m.mu.RUnlock()

	count := m.historyHead
	if m.historyFull {
		count = m.historyCap
	}
	out := make([]Event, 0, count)
	for i := 0; i < count; i++ {
		idx := (m.historyHead - 1 - i + m.historyCap) % m.historyCap
		out = append(out, m.history[idx])
	}
	return out
}

// MemoryClipboard is an in-memory ClipboardProvider useful for tests and headless environments.
type MemoryClipboard struct {
	mu   sync.RWMutex
	text string
}

func NewMemoryClipboard() *MemoryClipboard {
	return &MemoryClipboard{}
}

func (c *MemoryClipboard) Read() (string, error) {
	c.mu.RLock()
	defer c.mu.RUnlock()
	return c.text, nil
}

func (c *MemoryClipboard) Write(text string) error {
	c.mu.Lock()
	defer c.mu.Unlock()
	c.text = text
	return nil
}
