//go:build !windows

package syswin

// Tray is a no-op stub on non-Windows platforms.
type Tray struct{}

// StartTray returns (nil, nil) on non-Windows platforms.
func StartTray(tooltip string, onOpen, onQuit func()) (*Tray, error) {
	return nil, nil
}

// Active reports false on non-Windows platforms.
func (t *Tray) Active() bool {
	return false
}

// Notify is a no-op on non-Windows platforms.
func (t *Tray) Notify(title, message string) {}

// Stop is a no-op on non-Windows platforms.
func (t *Tray) Stop() {}
