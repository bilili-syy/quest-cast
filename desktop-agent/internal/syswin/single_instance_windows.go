//go:build windows

package syswin

import (
	"fmt"
	"sync"
	"syscall"
	"unsafe"
)

const errorAlreadyExists syscall.Errno = 183

var (
	kernel32DLL      = syscall.NewLazyDLL("kernel32.dll")
	procCreateMutexW = kernel32DLL.NewProc("CreateMutexW")
	procCloseHandle  = kernel32DLL.NewProc("CloseHandle")
)

// InstanceLock holds the OS single-instance mutex handle.
type InstanceLock struct {
	mu     sync.Mutex
	handle syscall.Handle
}

// AcquireSingleInstance creates or opens a named Win32 mutex.
// Returns (nil, true, nil) when another instance already owns the mutex.
func AcquireSingleInstance(name string) (*InstanceLock, bool, error) {
	if name == "" {
		name = DefaultSingleInstanceMutex
	}
	namePtr, err := syscall.UTF16PtrFromString(name)
	if err != nil {
		return nil, false, fmt.Errorf("encode mutex name: %w", err)
	}
	h, _, callErr := procCreateMutexW.Call(0, 0, uintptr(unsafe.Pointer(namePtr)))
	if h == 0 {
		return nil, false, fmt.Errorf("CreateMutexW failed: %w", callErr)
	}
	if callErr == errorAlreadyExists {
		_, _, _ = procCloseHandle.Call(h)
		return nil, true, nil
	}
	return &InstanceLock{handle: syscall.Handle(h)}, false, nil
}

// Release frees the underlying mutex handle.
func (l *InstanceLock) Release() error {
	if l == nil {
		return nil
	}
	l.mu.Lock()
	defer l.mu.Unlock()
	if l.handle == 0 {
		return nil
	}
	h := l.handle
	l.handle = 0
	r, _, err := procCloseHandle.Call(uintptr(h))
	if r == 0 {
		return err
	}
	return nil
}
