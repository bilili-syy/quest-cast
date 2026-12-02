//go:build !windows

package syswin

// InstanceLock is a no-op stub on non-Windows platforms.
type InstanceLock struct{}

// AcquireSingleInstance is a no-op stub on non-Windows platforms.
func AcquireSingleInstance(name string) (*InstanceLock, bool, error) {
	return &InstanceLock{}, false, nil
}

// Release is a no-op on non-Windows platforms.
func (l *InstanceLock) Release() error {
	return nil
}
