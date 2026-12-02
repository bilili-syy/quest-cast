//go:build !windows

package syswin

import "errors"

// ErrAutoStartUnsupported is returned when auto-start registry integration is invoked on non-Windows OSes.
var ErrAutoStartUnsupported = errors.New("Windows Registry auto-start is only supported on Windows")

// SetAutoStart is unsupported on non-Windows platforms.
func SetAutoStart(enabled bool, exePath string) error {
	if !enabled {
		return nil
	}
	return ErrAutoStartUnsupported
}

// IsAutoStartEnabled returns false on non-Windows platforms.
func IsAutoStartEnabled() (bool, error) {
	return false, nil
}
