package input

import (
	"errors"
	"math"
	"sync"
	"testing"

	"questcast-desktop/internal/protocol"
)

type mockBackend struct {
	mu     sync.Mutex
	events []protocol.ControlInputPayload
}

func (m *mockBackend) Execute(ev protocol.ControlInputPayload) error {
	m.mu.Lock()
	defer m.mu.Unlock()
	m.events = append(m.events, ev)
	return nil
}

func (m *mockBackend) last() protocol.ControlInputPayload {
	m.mu.Lock()
	defer m.mu.Unlock()
	return m.events[len(m.events)-1]
}

func TestControllerSafetyGuardAndClamping(t *testing.T) {
	mock := &mockBackend{}
	ctrl := NewController(mock)

	// Disabled by default
	if ctrl.Enabled() {
		t.Fatalf("expected controller to be disabled by default")
	}
	if err := ctrl.Execute(protocol.ControlInputPayload{Action: protocol.ActionTap, NX: 0.5, NY: 0.5}); !errors.Is(err, ErrControlDisabled) {
		t.Fatalf("expected ErrControlDisabled, got %v", err)
	}

	// Enable and verify clamping & normalization
	ctrl.SetEnabled(true)
	if !ctrl.Enabled() {
		t.Fatalf("expected controller to be enabled")
	}

	err := ctrl.Execute(protocol.ControlInputPayload{
		Action: " swipe ",
		NX:     -0.25,
		NY:     1.75,
		NX2:    math.NaN(),
		NY2:    0.42,
		Button: " right ",
	})
	if err != nil {
		t.Fatalf("Execute failed: %v", err)
	}
	got := mock.last()
	if got.Action != protocol.ActionSwipe || got.Button != protocol.ButtonRight {
		t.Fatalf("unexpected normalized action/button: %+v", got)
	}
	if got.NX != 0.0 || got.NY != 1.0 || got.NX2 != 0.0 || got.NY2 != 0.42 {
		t.Fatalf("coordinates not properly clamped: %+v", got)
	}

	// Reject unsupported action
	if err := ctrl.Execute(protocol.ControlInputPayload{Action: "SELF_DESTRUCT"}); !errors.Is(err, ErrUnsupportedAction) {
		t.Fatalf("expected ErrUnsupportedAction, got %v", err)
	}

	// Disable again
	ctrl.SetEnabled(false)
	if err := ctrl.Execute(protocol.ControlInputPayload{Action: protocol.ActionTextInput, Text: "hi"}); !errors.Is(err, ErrControlDisabled) {
		t.Fatalf("expected ErrControlDisabled after disabling, got %v", err)
	}
}

func TestControllerPressedButtonTrackingAndAutoRelease(t *testing.T) {
	mock := &mockBackend{}
	ctrl := NewController(mock)
	ctrl.SetEnabled(true)

	// Client A holds LEFT & RIGHT; Client B holds LEFT
	if err := ctrl.ExecuteForClient("client-a", protocol.ControlInputPayload{Action: protocol.ActionPointerDown, Button: protocol.ButtonLeft, NX: 0.2, NY: 0.2}); err != nil {
		t.Fatalf("client-a left down: %v", err)
	}
	if err := ctrl.ExecuteForClient("client-a", protocol.ControlInputPayload{Action: protocol.ActionPointerDown, Button: protocol.ButtonRight, NX: 0.2, NY: 0.2}); err != nil {
		t.Fatalf("client-a right down: %v", err)
	}
	if err := ctrl.ExecuteForClient("client-b", protocol.ControlInputPayload{Action: protocol.ActionPointerDown, Button: protocol.ButtonLeft, NX: 0.5, NY: 0.5}); err != nil {
		t.Fatalf("client-b left down: %v", err)
	}

	// Disconnect client-a -> RIGHT released immediately, LEFT remains held by client-b
	if err := ctrl.ReleaseClientButtons("client-a"); err != nil {
		t.Fatalf("ReleaseClientButtons(client-a): %v", err)
	}
	if got := mock.last(); got.Action != protocol.ActionPointerUp || got.Button != protocol.ButtonRight {
		t.Fatalf("expected synthesized RIGHT up, got %+v", got)
	}
	if pressed := ctrl.PressedButtons(); len(pressed) != 1 || pressed[0] != protocol.ButtonLeft {
		t.Fatalf("expected only LEFT still pressed, got %+v", pressed)
	}

	// Disabling control (emergency stop) automatically releases remaining LEFT button!
	ctrl.SetEnabled(false)
	if got := mock.last(); got.Action != protocol.ActionPointerUp || got.Button != protocol.ButtonLeft {
		t.Fatalf("expected SetEnabled(false) to synthesize LEFT up, got %+v", got)
	}
	if pressed := ctrl.PressedButtons(); len(pressed) != 0 {
		t.Fatalf("expected zero pressed buttons after SetEnabled(false), got %+v", pressed)
	}
}
