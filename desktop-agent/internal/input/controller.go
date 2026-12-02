package input

import (
	"errors"
	"fmt"
	"sort"
	"strings"
	"sync"
	"sync/atomic"

	"questcast-desktop/internal/protocol"
)

var (
	ErrControlDisabled     = errors.New("input: remote control is disabled on this host")
	ErrUnsupportedAction   = errors.New("input: unsupported control action")
	ErrUnsupportedPlatform = errors.New("input: native input injection is not supported on this platform")
)

// Backend executes normalized remote control events on the host OS.
type Backend interface {
	Execute(ev protocol.ControlInputPayload) error
}

// ButtonReleaser is optionally implemented by platform backends to synthesize
// bare mouse button-up events (e.g. MOUSEEVENTF_LEFTUP/RIGHTUP/MIDDLEUP) without moving the cursor.
type ButtonReleaser interface {
	ReleaseButtons(buttons ...string) error
}

// Controller wraps a platform Backend with an atomic safety guard (disabled by default)
// and per-client pressed mouse button tracking so stuck buttons are automatically released.
type Controller struct {
	enabled atomic.Bool
	backend Backend

	pressedMu      sync.Mutex
	pressedByOwner map[string]map[string]struct{}
}

// NewController creates a safety-guarded Controller using the platform's default backend.
// Remote control is disabled by default until explicitly enabled.
func NewController(backend Backend) *Controller {
	if backend == nil {
		backend = newPlatformBackend()
	}
	return &Controller{
		backend:        backend,
		pressedByOwner: make(map[string]map[string]struct{}),
	}
}

// Enabled reports whether local OS input injection is currently authorized.
func (c *Controller) Enabled() bool {
	return c.enabled.Load()
}

// SetEnabled toggles whether local OS input injection is authorized.
// Disabling control automatically releases any currently pressed mouse buttons.
func (c *Controller) SetEnabled(v bool) {
	c.enabled.Store(v)
	if !v {
		_ = c.ReleaseAllPressed()
	}
}

func normalizeMouseButton(button string) string {
	switch strings.ToUpper(strings.TrimSpace(button)) {
	case protocol.ButtonRight:
		return protocol.ButtonRight
	case protocol.ButtonMiddle:
		return protocol.ButtonMiddle
	default:
		return protocol.ButtonLeft
	}
}

// Execute validates authorization, clamps normalized coordinates, and dispatches to the backend
// under the default owner session.
func (c *Controller) Execute(ev protocol.ControlInputPayload) error {
	return c.ExecuteForClient("default", ev)
}

// ExecuteForClient validates authorization, clamps normalized coordinates, tracks pressed mouse
// buttons per client/session, and dispatches to the backend.
func (c *Controller) ExecuteForClient(clientID string, ev protocol.ControlInputPayload) error {
	if !c.enabled.Load() {
		return ErrControlDisabled
	}
	if strings.TrimSpace(clientID) == "" {
		clientID = "default"
	}

	ev.Action = strings.ToUpper(strings.TrimSpace(ev.Action))
	ev.Button = strings.ToUpper(strings.TrimSpace(ev.Button))
	ev.KeyCode = strings.ToUpper(strings.TrimSpace(ev.KeyCode))
	ev.NX = protocol.ClampNormalized(ev.NX)
	ev.NY = protocol.ClampNormalized(ev.NY)
	ev.NX2 = protocol.ClampNormalized(ev.NX2)
	ev.NY2 = protocol.ClampNormalized(ev.NY2)

	switch ev.Action {
	case protocol.ActionPointerMove,
		protocol.ActionPointerDown,
		protocol.ActionPointerUp,
		protocol.ActionTap,
		protocol.ActionLongPress,
		protocol.ActionSwipe,
		protocol.ActionScroll,
		protocol.ActionKeyEvent,
		protocol.ActionTextInput:
		if err := c.backend.Execute(ev); err != nil {
			return err
		}
		switch ev.Action {
		case protocol.ActionPointerDown:
			btn := normalizeMouseButton(ev.Button)
			c.pressedMu.Lock()
			if c.pressedByOwner == nil {
				c.pressedByOwner = make(map[string]map[string]struct{})
			}
			set := c.pressedByOwner[clientID]
			if set == nil {
				set = make(map[string]struct{})
				c.pressedByOwner[clientID] = set
			}
			set[btn] = struct{}{}
			c.pressedMu.Unlock()
		case protocol.ActionPointerUp:
			btn := normalizeMouseButton(ev.Button)
			c.pressedMu.Lock()
			if set, ok := c.pressedByOwner[clientID]; ok {
				delete(set, btn)
				if len(set) == 0 {
					delete(c.pressedByOwner, clientID)
				}
			}
			c.pressedMu.Unlock()
		}
		return nil
	default:
		return fmt.Errorf("%w: %q", ErrUnsupportedAction, ev.Action)
	}
}

// PressedButtons returns a sorted snapshot of all currently pressed mouse buttons across clients.
func (c *Controller) PressedButtons() []string {
	c.pressedMu.Lock()
	defer c.pressedMu.Unlock()
	union := make(map[string]struct{})
	for _, set := range c.pressedByOwner {
		for btn := range set {
			union[btn] = struct{}{}
		}
	}
	out := make([]string, 0, len(union))
	for btn := range union {
		out = append(out, btn)
	}
	sort.Strings(out)
	return out
}

// ReleaseClientButtons releases all mouse buttons currently held by clientID (unless held by another client).
func (c *Controller) ReleaseClientButtons(clientID string) error {
	if strings.TrimSpace(clientID) == "" {
		return nil
	}
	c.pressedMu.Lock()
	owned := c.pressedByOwner[clientID]
	delete(c.pressedByOwner, clientID)
	if len(owned) == 0 {
		c.pressedMu.Unlock()
		return nil
	}
	var toRelease []string
	for btn := range owned {
		stillHeld := false
		for _, other := range c.pressedByOwner {
			if _, ok := other[btn]; ok {
				stillHeld = true
				break
			}
		}
		if !stillHeld {
			toRelease = append(toRelease, btn)
		}
	}
	c.pressedMu.Unlock()

	sort.Strings(toRelease)
	return c.releaseBackendButtons(toRelease...)
}

// ReleaseButtons synthesizes mouse button-up events for the specified buttons and clears their pressed state.
func (c *Controller) ReleaseButtons(buttons ...string) error {
	if len(buttons) == 0 {
		return nil
	}
	seen := make(map[string]struct{}, len(buttons))
	normalized := make([]string, 0, len(buttons))
	for _, b := range buttons {
		nb := normalizeMouseButton(b)
		if _, ok := seen[nb]; !ok {
			seen[nb] = struct{}{}
			normalized = append(normalized, nb)
		}
	}
	sort.Strings(normalized)

	c.pressedMu.Lock()
	for owner, set := range c.pressedByOwner {
		for _, nb := range normalized {
			delete(set, nb)
		}
		if len(set) == 0 {
			delete(c.pressedByOwner, owner)
		}
	}
	c.pressedMu.Unlock()

	return c.releaseBackendButtons(normalized...)
}

// ReleaseAllPressed synthesizes mouse button-up events for every currently pressed mouse button across all clients.
func (c *Controller) ReleaseAllPressed() error {
	c.pressedMu.Lock()
	union := make(map[string]struct{})
	for _, set := range c.pressedByOwner {
		for btn := range set {
			union[btn] = struct{}{}
		}
	}
	c.pressedByOwner = make(map[string]map[string]struct{})
	c.pressedMu.Unlock()

	if len(union) == 0 {
		return nil
	}
	buttons := make([]string, 0, len(union))
	for btn := range union {
		buttons = append(buttons, btn)
	}
	sort.Strings(buttons)
	return c.releaseBackendButtons(buttons...)
}

func (c *Controller) releaseBackendButtons(buttons ...string) error {
	if len(buttons) == 0 {
		return nil
	}
	if releaser, ok := c.backend.(ButtonReleaser); ok {
		return releaser.ReleaseButtons(buttons...)
	}
	var firstErr error
	for _, btn := range buttons {
		if err := c.backend.Execute(protocol.ControlInputPayload{
			Action: protocol.ActionPointerUp,
			Button: btn,
		}); err != nil && firstErr == nil {
			firstErr = err
		}
	}
	return firstErr
}
